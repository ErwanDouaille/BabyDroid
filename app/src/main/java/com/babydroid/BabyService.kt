package com.babydroid

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class BabyState(
    val running: Boolean = false,
    val parents: Int = 0,
    val level: Int = 0,
    val error: String? = null,
)

/**
 * Baby mode: hosts the monitor. Captures camera + microphone and streams them to every
 * parent phone that connects.
 */
class BabyService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.babydroid.baby.START"
        const val ACTION_STOP = "com.babydroid.baby.STOP"
        const val EXTRA_FRONT = "front"
        const val EXTRA_PASSWORD = "password"
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val MAX_CONNECTIONS = 8

        private const val CHANNEL = "baby"
        private const val NOTIFICATION_ID = 1
        private const val FRAME_INTERVAL_MS = 100L
        private const val JPEG_QUALITY = 60

        val state = MutableStateFlow(BabyState())
        val preview = MutableStateFlow<Bitmap?>(null)

        /** Whether the camera is on and video is sent. Can be changed live from any phone. */
        val videoEnabled = MutableStateFlow(true)

        fun start(context: Context, frontCamera: Boolean, video: Boolean, password: String) {
            videoEnabled.value = video
            val intent = Intent(context, BabyService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_FRONT, frontCamera)
                .putExtra(EXTRA_PASSWORD, password)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, BabyService::class.java).setAction(ACTION_STOP))
        }
    }

    /** One connected parent phone. */
    private class Client(val socket: Socket, val out: DataOutputStream, val channel: SecureChannel) {
        val audio = LinkedBlockingQueue<ByteArray>(64)
        val frame = AtomicReference<ByteArray?>()
    }

    @Volatile private var running = false
    private var frontCamera = false
    private var password = ""
    private val salt = Crypto.randomBytes(Crypto.SALT_BYTES)
    @Volatile private var masterKey = ByteArray(0)
    private val openConnections = java.util.concurrent.atomic.AtomicInteger()
    private var cameraProvider: ProcessCameraProvider? = null
    private var serverSocket: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private var serverThread: Thread? = null
    private var audioThread: Thread? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var registration: NsdManager.RegistrationListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> if (!running) {
                password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
                if (password.length < Crypto.MIN_PASSWORD_LENGTH) stopSelf()
                else begin(intent.getBooleanExtra(EXTRA_FRONT, false))
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(frontCamera: Boolean) {
        val types = if (Build.VERSION.SDK_INT >= 30) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else 0
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), types)
        } catch (e: Exception) {
            stopSelf()
            return
        }
        running = true
        state.value = BabyState(running = true)
        acquireLocks()
        serverThread = Thread(::serverLoop, "baby-server").also { it.start() }
        audioThread = Thread(::audioLoop, "baby-audio").also { it.start() }
        this.frontCamera = frontCamera
        lifecycleScope.launch {
            videoEnabled.collect { enabled -> if (enabled) startCamera() else stopCamera() }
        }
    }

    override fun onDestroy() {
        running = false
        unregisterNsd()
        runCatching { serverSocket?.close() }
        clients.forEach { runCatching { it.socket.close() } }
        audioThread?.interrupt()
        cameraExecutor.shutdown()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        state.value = BabyState()
        preview.value = null
        super.onDestroy()
    }

    // --- network -------------------------------------------------------------------------

    private fun serverLoop() {
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(Protocol.PORT))
            }
        } catch (e: Exception) {
            state.update { it.copy(error = "Cannot listen on port ${Protocol.PORT}: ${e.message}") }
            return
        }
        serverSocket = server
        masterKey = Crypto.masterKey(password, salt)
        ContextCompat.getMainExecutor(this).execute { registerNsd() }

        while (running) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                break
            }
            // Bounds the threads a misbehaving device on the network can make us create,
            // and the rate at which passwords can be guessed.
            if (openConnections.incrementAndGet() > MAX_CONNECTIONS) {
                openConnections.decrementAndGet()
                runCatching { socket.close() }
                continue
            }
            Thread({
                try {
                    clientLoop(socket)
                } finally {
                    openConnections.decrementAndGet()
                }
            }, "baby-client").apply { isDaemon = true }.start()
        }
    }

    /**
     * Handles one parent phone: version check, password check, then starts streaming to it
     * and keeps reading its commands until the connection closes.
     */
    private fun clientLoop(socket: Socket) {
        var client: Client? = null
        var problem: String? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
            val input = DataInputStream(socket.getInputStream())

            val channel = try {
                Handshake.acceptParent(input, out, masterKey, salt, Build.MODEL)
            } catch (e: IncompatibleVersionException) {
                problem = "A phone with an incompatible BabyDroid version tried to connect. " +
                    "Install the same version on all phones."
                return
            } catch (e: WrongPasswordException) {
                problem = "A phone tried to connect with a wrong password."
                Thread.sleep(1000) // slows down password guessing
                return
            }

            socket.soTimeout = 0
            val accepted = Client(socket, out, channel)
            client = accepted
            clients.add(accepted)
            state.update { it.copy(parents = clients.size, error = null) }
            Thread({ sendLoop(accepted) }, "baby-send").apply { isDaemon = true }.start()

            while (running) {
                val (type, payload) = channel.receive(input, 1024)
                if (type == Protocol.TYPE_SET_VIDEO && payload.isNotEmpty()) {
                    videoEnabled.value = payload[0].toInt() != 0
                }
            }
        } catch (e: Exception) {
            // connection closed
        } finally {
            if (problem != null && running) state.update { it.copy(error = problem) }
            if (client != null) drop(client) else runCatching { socket.close() }
        }
    }

    /** Streams encrypted audio and video to one parent until its connection fails. */
    private fun sendLoop(client: Client) {
        try {
            val socket = client.socket
            val out = client.out
            var sentVideoState: Boolean? = null
            while (running && !socket.isClosed) {
                val video = videoEnabled.value
                if (video != sentVideoState) {
                    send(client, Protocol.TYPE_VIDEO_STATE, byteArrayOf(if (video) 1 else 0))
                    sentVideoState = video
                }
                // Audio has priority; video only ever sends the most recent frame.
                val audio = client.audio.poll(30, TimeUnit.MILLISECONDS)
                if (audio != null) send(client, Protocol.TYPE_AUDIO, audio)
                val frame = client.frame.getAndSet(null)
                if (frame != null && video) send(client, Protocol.TYPE_VIDEO, frame)
                out.flush()
            }
        } catch (e: Exception) {
            // parent disconnected
        } finally {
            drop(client)
        }
    }

    private fun send(client: Client, type: Int, payload: ByteArray) =
        client.channel.send(client.out, type, payload)

    private fun drop(client: Client) {
        runCatching { client.socket.close() }
        if (clients.remove(client)) state.update { it.copy(parents = clients.size) }
    }

    // --- discovery -----------------------------------------------------------------------

    private fun registerNsd() {
        if (!running || registration != null) return
        val info = NsdServiceInfo().apply {
            serviceName = "Baby ${Build.MODEL}"
            serviceType = Protocol.SERVICE_TYPE
            port = Protocol.PORT
            setAttribute(Protocol.VERSION_ATTRIBUTE, Protocol.VERSION.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                state.update { it.copy(error = "Network discovery unavailable — connect using the IP address") }
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
        }
        registration = listener
        runCatching {
            getSystemService(NsdManager::class.java)
                .registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterNsd() {
        registration?.let { runCatching { getSystemService(NsdManager::class.java).unregisterService(it) } }
        registration = null
    }

    // --- audio ---------------------------------------------------------------------------

    @SuppressLint("MissingPermission") // checked by the activity before the service starts
    private fun audioLoop() {
        val minBuffer = AudioRecord.getMinBufferSize(
            Protocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                Protocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, Protocol.AUDIO_CHUNK_BYTES * 4),
            )
        } catch (e: Exception) {
            return
        }
        try {
            record.startRecording()
            val buffer = ByteArray(Protocol.AUDIO_CHUNK_BYTES)
            while (running) {
                var filled = 0
                while (filled < buffer.size && running) {
                    val n = record.read(buffer, filled, buffer.size - filled)
                    if (n <= 0) return
                    filled += n
                }
                val level = Protocol.level(buffer, filled)
                state.update { it.copy(level = level) }
                if (clients.isNotEmpty()) {
                    val chunk = buffer.copyOf(filled)
                    clients.forEach { it.audio.offer(chunk) } // dropped for a parent whose link is stalled
                }
            }
        } catch (e: Exception) {
            // recording stopped
        } finally {
            runCatching { record.stop() }
            record.release()
        }
    }

    // --- camera --------------------------------------------------------------------------

    private fun stopCamera() {
        runCatching { cameraProvider?.unbindAll() }
        clients.forEach { it.frame.set(null) }
        preview.value = null
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!running || !videoEnabled.value) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                )
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                var lastFrameAt = 0L
                val jpeg = ByteArrayOutputStream(64 * 1024)
                analysis.setAnalyzer(cameraExecutor) { image ->
                    try {
                        val now = SystemClock.elapsedRealtime()
                        if (running && videoEnabled.value && now - lastFrameAt >= FRAME_INTERVAL_MS) {
                            lastFrameAt = now
                            var bitmap = image.toBitmap()
                            val rotation = image.imageInfo.rotationDegrees
                            if (rotation != 0) {
                                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                                bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                            }
                            if (clients.isNotEmpty()) {
                                jpeg.reset()
                                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
                                val bytes = jpeg.toByteArray()
                                clients.forEach { it.frame.set(bytes) }
                            }
                            if (videoEnabled.value) preview.value = bitmap
                        }
                    } catch (e: Exception) {
                        // skip this frame
                    } finally {
                        image.close()
                    }
                }

                val wanted = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val other = if (frontCamera) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                val selector = if (provider.hasCamera(wanted)) wanted else other
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, analysis)
            } catch (e: Exception) {
                // No usable camera: audio keeps streaming.
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // --- misc ----------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "babydroid:baby")
            .apply { acquire() }
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "babydroid:baby")
            .apply { acquire() }
    }

    private fun buildNotification(): android.app.Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Baby station", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("BabyDroid — baby station")
            .setContentText("Camera and microphone are available to parent phones")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
