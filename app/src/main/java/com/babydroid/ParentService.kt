package com.babydroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.Executors
import java.net.InetSocketAddress
import java.net.Socket

data class ParentState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val babyName: String = "",
    val videoEnabled: Boolean = true,
    val level: Int = 0,
    val alarm: String? = null,
    val error: String? = null,
)

/** Parent mode: connects to the baby phone, plays the baby's audio/video and raises the alarm. */
class ParentService : Service() {

    companion object {
        const val ACTION_START = "com.babydroid.parent.START"
        const val ACTION_STOP = "com.babydroid.parent.STOP"
        const val ACTION_STOP_ALARM = "com.babydroid.parent.STOP_ALARM"
        const val ACTION_SET_VIDEO = "com.babydroid.parent.SET_VIDEO"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_HOST = "host"
        const val EXTRA_NAME = "name"
        const val EXTRA_PASSWORD = "password"

        private const val CHANNEL_MONITOR = "parent"
        private const val CHANNEL_ALARM = "alarm"
        private const val NOTIFICATION_ID = 2
        private const val ALARM_NOTIFICATION_ID = 3

        private const val PREFS = "babydroid"
        private const val PREF_THRESHOLD = "threshold"
        private const val PREF_LIVE_AUDIO = "liveAudio"

        private const val NOISE_CHUNKS_TO_TRIGGER = 4      // ~320 ms of sustained noise
        private const val ALARM_MAX_MS = 30_000L
        private const val ALARM_COOLDOWN_MS = 10_000L
        private const val CONNECTION_LOST_GRACE_MS = 15_000L
        private const val READ_TIMEOUT_MS = 8_000

        val state = MutableStateFlow(ParentState())
        val frame = MutableStateFlow<Bitmap?>(null)
        val threshold = MutableStateFlow(60)
        val liveAudio = MutableStateFlow(true)

        fun loadSettings(context: Context) {
            val prefs = context.getSharedPreferences(PREFS, MODE_PRIVATE)
            threshold.value = prefs.getInt(PREF_THRESHOLD, 60)
            liveAudio.value = prefs.getBoolean(PREF_LIVE_AUDIO, true)
        }

        fun setThreshold(context: Context, value: Int) {
            threshold.value = value
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(PREF_THRESHOLD, value).apply()
        }

        fun setLiveAudio(context: Context, enabled: Boolean) {
            liveAudio.value = enabled
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_LIVE_AUDIO, enabled).apply()
        }

        /** Why the last monitoring session ended by itself (e.g. wrong password), if it did. */
        val lastError = MutableStateFlow<String?>(null)

        fun start(context: Context, host: String, name: String, password: String) {
            lastError.value = null
            ContextCompat.startForegroundService(
                context,
                Intent(context, ParentService::class.java).setAction(ACTION_START)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_PASSWORD, password),
            )
        }

        fun stop(context: Context) = send(context, ACTION_STOP)
        fun stopAlarm(context: Context) = send(context, ACTION_STOP_ALARM)

        /** Asks the baby phone to turn its camera on or off. */
        fun setVideo(context: Context, enabled: Boolean) = send(context, ACTION_SET_VIDEO, enabled)

        private fun send(context: Context, action: String, enabled: Boolean = false) {
            if (state.value.running) {
                context.startService(
                    Intent(context, ParentService::class.java).setAction(action).putExtra(EXTRA_ENABLED, enabled)
                )
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var host = ""
    @Volatile private var linkEstablished = false
    @Volatile private var incompatible = false
    @Volatile private var wrongPassword = false
    private var password = ""
    private var masterSalt = ByteArray(0)
    private var masterKey = ByteArray(0)

    /** Encrypted channel to the baby phone, available once the password has been sent. */
    private class Link(val out: DataOutputStream, val channel: SecureChannel)
    @Volatile private var link: Link? = null
    @Volatile private var clientSocket: Socket? = null
    private val commandExecutor = Executors.newSingleThreadExecutor()
    private var networkThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var ringtone: Ringtone? = null
    private var alarmActive = false
    private var cooldownUntil = 0L
    private val autoStopAlarm = Runnable { stopAlarm() }
    private val connectionLost = Runnable {
        if (running && !state.value.connected) startAlarm("Connection to the baby phone was lost")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running) {
                password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
                begin(intent.getStringExtra(EXTRA_HOST).orEmpty(), intent.getStringExtra(EXTRA_NAME).orEmpty())
            }
            ACTION_STOP_ALARM -> if (running) stopAlarm() else stopSelf()
            ACTION_SET_VIDEO -> if (running) sendSetVideo(intent.getBooleanExtra(EXTRA_ENABLED, true)) else stopSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(host: String, name: String) {
        this.host = host
        loadSettings(this)
        createChannels()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, monitorNotification(), type)
        } catch (e: Exception) {
            stopSelf()
            return
        }
        running = true
        state.value = ParentState(running = true, babyName = name.ifEmpty { host })
        acquireLocks()
        audioTrack = createAudioTrack()
        networkThread = Thread(::networkLoop, "parent-net").also { it.start() }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        commandExecutor.shutdownNow()
        silenceAlarm()
        runCatching { clientSocket?.close() }
        networkThread?.interrupt()
        runCatching { networkThread?.join(1000) }
        runCatching { audioTrack?.release() }
        audioTrack = null
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        state.value = ParentState()
        frame.value = null
        super.onDestroy()
    }

    // --- network -------------------------------------------------------------------------

    /** Connects to the baby phone and keeps reconnecting for as long as monitoring runs. */
    private fun networkLoop() {
        while (running) {
            var reached = false
            linkEstablished = false
            incompatible = false
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, Protocol.PORT), 4000)
                reached = true
                clientSocket = socket
                receive(socket)
            } catch (e: Exception) {
                // baby phone unreachable or connection dropped: retry below
            } finally {
                link = null
                clientSocket = null
                runCatching { socket.close() }
            }
            if (!running) break
            if (wrongPassword) {
                // Retrying cannot help: go back to the list so the password can be corrected.
                lastError.value = "Wrong password for ${state.value.babyName}."
                handler.post { stopSelf() }
                break
            }
            val wasConnected = linkEstablished
            state.update {
                it.copy(
                    connected = false,
                    level = 0,
                    error = when {
                        incompatible ->
                            "The baby phone runs an incompatible BabyDroid version. " +
                                "Install the same version on all phones."
                        reached && !wasConnected ->
                            "That phone did not answer as a baby station. Check that it runs " +
                                "Baby station with the same BabyDroid version."
                        else -> it.error
                    },
                )
            }
            if (wasConnected) {
                handler.removeCallbacks(connectionLost)
                handler.postDelayed(connectionLost, CONNECTION_LOST_GRACE_MS)
            }
            try {
                Thread.sleep(2000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun sendSetVideo(enabled: Boolean) {
        val link = link ?: return
        commandExecutor.execute {
            runCatching {
                synchronized(link) {
                    val payload = byteArrayOf(if (enabled) 1 else 0)
                    link.channel.send(link.out, Protocol.TYPE_SET_VIDEO, payload)
                    link.out.flush()
                }
            }
        }
    }

    private fun receive(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = READ_TIMEOUT_MS // audio flows constantly, so silence means a dead link
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
        val out = DataOutputStream(socket.getOutputStream())

        val channel = try {
            Handshake.connectToBaby(input, out, Build.MODEL) { salt ->
                if (!salt.contentEquals(masterSalt)) {
                    masterKey = Crypto.masterKey(password, salt)
                    masterSalt = salt
                }
                masterKey
            }
        } catch (e: IncompatibleVersionException) {
            incompatible = true
            throw e
        }
        link = Link(out, channel)

        var loudChunks = 0
        while (running) {
            val (type, payload) = try {
                channel.receive(input, Protocol.MAX_PAYLOAD)
            } catch (e: WrongPasswordException) {
                wrongPassword = true
                throw e
            } catch (e: java.security.GeneralSecurityException) {
                // Undecipherable from the very first message: the passwords differ.
                wrongPassword = !linkEstablished
                throw e
            }
            val length = payload.size

            if (!linkEstablished) {
                linkEstablished = true
                handler.removeCallbacks(connectionLost)
                handler.post { if (state.value.alarm?.startsWith("Connection") == true) stopAlarm(cooldown = false) }
                state.update { it.copy(connected = true, videoEnabled = true, error = null) }
            }

            when (type) {

                Protocol.TYPE_VIDEO_STATE -> {
                    val enabled = length >= 1 && payload[0].toInt() != 0
                    state.update { it.copy(videoEnabled = enabled) }
                    if (!enabled) frame.value = null
                }

                Protocol.TYPE_VIDEO -> {
                    BitmapFactory.decodeByteArray(payload, 0, length)?.let { frame.value = it }
                }

                Protocol.TYPE_AUDIO -> {
                    val level = Protocol.level(payload, length)
                    state.update { it.copy(level = level) }
                    loudChunks = if (level >= threshold.value) loudChunks + 1 else maxOf(0, loudChunks - 1)
                    if (loudChunks >= NOISE_CHUNKS_TO_TRIGGER) {
                        loudChunks = 0
                        handler.post { startAlarm("The baby is making noise") }
                    }
                    if (liveAudio.value) {
                        // Non-blocking: if playback falls behind, drop audio rather than build up delay.
                        runCatching {
                            audioTrack?.write(payload, 0, length, AudioTrack.WRITE_NON_BLOCKING)
                        }
                    }
                }
            }
        }
    }

    private fun createAudioTrack(): AudioTrack? = try {
        val minBuffer = AudioTrack.getMinBufferSize(
            Protocol.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(Protocol.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, Protocol.AUDIO_CHUNK_BYTES * 5)) // ~400 ms
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
    } catch (e: Exception) {
        null
    }

    // --- alarm (main thread only) --------------------------------------------------------

    private fun startAlarm(reason: String) {
        if (!running || alarmActive || SystemClock.elapsedRealtime() < cooldownUntil) return
        alarmActive = true
        state.update { it.copy(alarm = reason) }

        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone = runCatching {
            RingtoneManager.getRingtone(this, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM) // rings even when the phone is on silent
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        }.getOrNull()

        runCatching {
            vibrator().vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0))
        }

        getSystemService(NotificationManager::class.java)
            .notify(ALARM_NOTIFICATION_ID, alarmNotification(reason))
        handler.postDelayed(autoStopAlarm, ALARM_MAX_MS)
    }

    private fun stopAlarm(cooldown: Boolean = true) {
        if (!alarmActive) return
        silenceAlarm()
        if (cooldown) cooldownUntil = SystemClock.elapsedRealtime() + ALARM_COOLDOWN_MS
        state.update { it.copy(alarm = null) }
    }

    private fun silenceAlarm() {
        alarmActive = false
        handler.removeCallbacks(autoStopAlarm)
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { vibrator().cancel() }
        getSystemService(NotificationManager::class.java).cancel(ALARM_NOTIFICATION_ID)
    }

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

    // --- misc ----------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "babydroid:parent")
            .apply { acquire() }
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "babydroid:parent")
            .apply { acquire() }
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MONITOR, "Parent station", NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            // The service plays the sound and vibration itself, so the channel stays silent.
            NotificationChannel(CHANNEL_ALARM, "Alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun monitorNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("BabyDroid — parent station")
            .setContentText("Listening to the baby phone")
            .setContentIntent(openApp())
            .setOngoing(true)
            .build()

    private fun alarmNotification(reason: String): Notification {
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ParentService::class.java).setAction(ACTION_STOP_ALARM),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("BabyDroid alarm")
            .setContentText(reason)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(openApp())
            .addAction(0, "Stop alarm", stop)
            .setOngoing(true)
            .build()
    }
}
