package com.babydroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val AlarmRed = Color(0xFFE5484D)
private val OkGreen = Color(0xFF46A758)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ParentService.loadSettings(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.safeDrawingPadding()) { App() }
                }
            }
        }
    }
}

@Composable
private fun App() {
    val baby by BabyService.state.collectAsStateWithLifecycle()
    val parent by ParentService.state.collectAsStateWithLifecycle()
    var setup by rememberSaveable { mutableStateOf("") }

    when {
        baby.running -> BabyScreen(baby)
        parent.running -> ParentScreen(parent)
        setup == "baby" -> BabySetupScreen(onBack = { setup = "" })
        setup == "parent" -> ParentSetupScreen(onBack = { setup = "" })
        else -> HomeScreen(onBaby = { setup = "baby" }, onParent = { setup = "parent" })
    }
}

// --- home ----------------------------------------------------------------------------------

@Composable
private fun HomeScreen(onBaby: () -> Unit, onParent: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("BabyDroid", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
        Text(
            "Local baby monitor — all phones on the same Wi-Fi",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(40.dp))
        ModeCard(
            title = "Baby station",
            description = "Start this one first. Stays near the baby and shares its camera and microphone.",
            onClick = onBaby,
        )
        Spacer(Modifier.height(16.dp))
        ModeCard(
            title = "Parent station",
            description = "Finds the baby phone, plays sound and video, and rings when the baby is loud. " +
                "Several parent phones can watch at once.",
            onClick = onParent,
        )
    }
}

@Composable
private fun ModeCard(title: String, description: String, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(20.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(4.dp))
            Text(description, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

// --- baby: options before starting ---------------------------------------------------------

@Composable
private fun BabySetupScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var frontCamera by rememberSaveable { mutableStateOf(false) }
    var sendVideo by rememberSaveable { mutableStateOf(true) }
    var password by rememberSaveable { mutableStateOf(PasswordStore.load(context, PasswordStore.BABY)) }
    val passwordOk = password.length >= Crypto.MIN_PASSWORD_LENGTH
    var permissionDenied by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    val permissions = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
    }

    fun hasPermissions() =
        context.granted(Manifest.permission.CAMERA) && context.granted(Manifest.permission.RECORD_AUDIO)

    fun begin() {
        PasswordStore.save(context, PasswordStore.BABY, password)
        BabyService.start(context, frontCamera, sendVideo, password)
        context.requestBatteryExemption()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionDenied = !hasPermissions()
        if (!permissionDenied) begin()
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Baby station", style = MaterialTheme.typography.headlineMedium)
        Text(
            "This phone stays near the baby. Parent phones on the same Wi-Fi will find it and connect.",
            style = MaterialTheme.typography.bodyLarge,
        )
        PasswordField(password, onChange = { password = it }, label = "Password for parent phones")
        Text(
            "At least ${Crypto.MIN_PASSWORD_LENGTH} characters. Parent phones must enter it to connect; " +
                "sound and video are encrypted with it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Send video (off = sound only)", Modifier.weight(1f))
            Switch(checked = sendVideo, onCheckedChange = { sendVideo = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Use the front camera", Modifier.weight(1f))
            Switch(checked = frontCamera, onCheckedChange = { frontCamera = it })
        }
        if (permissionDenied) {
            Text(
                "Camera and microphone permissions are required for the baby station.",
                color = AlarmRed,
            )
        }
        Button(
            enabled = passwordOk,
            onClick = { if (hasPermissions()) begin() else permissionLauncher.launch(permissions) },
        ) {
            Text("Start")
        }
        OutlinedButton(onClick = onBack) { Text("Back") }
    }
}

// --- parent: pick the baby phone -----------------------------------------------------------

@Composable
private fun ParentSetupScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val finder = remember { BabyFinder(context) }
    val babies by finder.babies.collectAsStateWithLifecycle()
    var manualIp by rememberSaveable { mutableStateOf("") }
    var pending by remember { mutableStateOf<FoundBaby?>(null) }
    var password by rememberSaveable { mutableStateOf(PasswordStore.load(context, PasswordStore.PARENT)) }
    val passwordOk = password.length >= Crypto.MIN_PASSWORD_LENGTH
    val lastError by ParentService.lastError.collectAsStateWithLifecycle()

    BackHandler(onBack = onBack)
    DisposableEffect(Unit) {
        finder.start()
        onDispose { finder.stop() }
    }

    fun connect(target: FoundBaby) {
        PasswordStore.save(context, PasswordStore.PARENT, password)
        ParentService.start(context, target.host, target.name, password)
        context.requestBatteryExemption()
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // alarms still ring without the notification permission
        pending?.let { connect(it) }
        pending = null
    }

    fun select(target: FoundBaby) {
        if (!passwordOk) return
        if (Build.VERSION.SDK_INT >= 33 && !context.granted(Manifest.permission.POST_NOTIFICATIONS)) {
            pending = target
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            connect(target)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Parent station", style = MaterialTheme.typography.headlineMedium)
        lastError?.let { Text(it, color = AlarmRed, style = MaterialTheme.typography.bodyLarge) }
        PasswordField(password, onChange = { password = it }, label = "Password set on the baby phone")
        Text(
            if (passwordOk) "Choose the baby phone to watch:"
            else "Enter the password (at least ${Crypto.MIN_PASSWORD_LENGTH} characters), then choose the baby phone:",
            style = MaterialTheme.typography.bodyLarge,
        )

        if (babies.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.width(20.dp).height(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(
                    "Scanning the network… start Baby station on the other phone.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        babies.forEach { found ->
            Card(
                Modifier.fillMaxWidth().clickable { select(found) },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(found.name, style = MaterialTheme.typography.titleMedium)
                    Text(found.host, style = MaterialTheme.typography.bodySmall)
                    if (!found.compatible) {
                        Text(
                            "Different BabyDroid version — install the same version on both phones.",
                            style = MaterialTheme.typography.bodySmall,
                            color = AlarmRed,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "Not found? Enter the IP address shown on the baby phone:",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manualIp,
                onValueChange = { manualIp = it.trim() },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("192.168.1.20") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Spacer(Modifier.width(12.dp))
            Button(enabled = manualIp.isNotEmpty() && passwordOk, onClick = { select(FoundBaby(manualIp, manualIp)) }) {
                Text("Connect")
            }
        }
        OutlinedButton(onClick = onBack) { Text("Back") }
    }
}

// --- baby: streaming -----------------------------------------------------------------------

@Composable
private fun BabyScreen(state: BabyState) {
    val context = LocalContext.current
    val preview by BabyService.preview.collectAsStateWithLifecycle()
    val videoEnabled by BabyService.videoEnabled.collectAsStateWithLifecycle()
    var ip by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.parents) { ip = localIpAddress(context) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Baby station", style = MaterialTheme.typography.headlineMedium)
        BatteryWarning()
        StatusLine(
            ok = state.parents > 0,
            text = when (state.parents) {
                0 -> "Waiting for a parent phone…"
                1 -> "1 parent phone connected"
                else -> "${state.parents} parent phones connected"
            },
        )
        ip?.let {
            Text(
                "IP address of this phone: $it",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.error?.let { Text(it, color = AlarmRed) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Send video", Modifier.weight(1f))
            Switch(checked = videoEnabled, onCheckedChange = { BabyService.videoEnabled.value = it })
        }
        VideoBox(
            if (videoEnabled) preview else null,
            placeholder = if (videoEnabled) "Starting camera…" else "Video is off — sound only",
        )
        Text("Microphone", style = MaterialTheme.typography.labelLarge)
        LinearProgressIndicator(
            progress = { state.level / 100f },
            modifier = Modifier.fillMaxWidth().height(8.dp),
            drawStopIndicator = {},
        )
        Text(
            "You can turn the screen off: streaming continues in the background. " +
                "Keep the phone plugged in.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = { BabyService.stop(context) },
            colors = ButtonDefaults.buttonColors(containerColor = AlarmRed, contentColor = Color.White),
        ) { Text("Stop") }
    }
}

// --- parent --------------------------------------------------------------------------------

@Composable
private fun ParentScreen(state: ParentState) {
    val context = LocalContext.current
    val frame by ParentService.frame.collectAsStateWithLifecycle()
    val threshold by ParentService.threshold.collectAsStateWithLifecycle()
    val liveAudio by ParentService.liveAudio.collectAsStateWithLifecycle()
    var rotation by rememberSaveable { mutableIntStateOf(0) }
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Parent station", style = MaterialTheme.typography.headlineMedium)
        BatteryWarning()

        state.alarm?.let { reason ->
            Card(colors = CardDefaults.cardColors(containerColor = AlarmRed)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(reason, color = Color.White, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { ParentService.stopAlarm(context) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = AlarmRed),
                    ) { Text("Stop alarm") }
                }
            }
        }

        StatusLine(
            ok = state.connected,
            text = if (state.connected) "Connected to ${state.babyName}" else "Connecting to ${state.babyName}…",
        )
        if (!state.connected) {
            Text(
                "Reconnects automatically as soon as the baby phone is reachable.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.error?.let { Text(it, color = AlarmRed) }

        val shown = remember(frame, rotation) { frame?.rotated(rotation) }
        if (state.connected) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Video", Modifier.weight(1f))
                Switch(checked = state.videoEnabled, onCheckedChange = { ParentService.setVideo(context, it) })
            }
        }
        VideoBox(
            if (state.connected && state.videoEnabled) shown else null,
            placeholder = if (state.connected && !state.videoEnabled) "Video is off — sound only" else "No video",
        )
        if (state.connected && state.videoEnabled) {
            OutlinedButton(onClick = { rotation = (rotation + 90) % 360 }) { Text("Rotate video") }
        }

        Text("Noise level", style = MaterialTheme.typography.labelLarge)
        LinearProgressIndicator(
            progress = { state.level / 100f },
            modifier = Modifier.fillMaxWidth().height(8.dp),
            color = if (state.level >= threshold) AlarmRed else OkGreen,
            drawStopIndicator = {},
        )
        Text("Alarm threshold: $threshold", style = MaterialTheme.typography.labelLarge)
        Slider(
            value = threshold.toFloat(),
            onValueChange = { ParentService.setThreshold(context, it.toInt()) },
            valueRange = 10f..100f,
        )
        Text(
            "The phone rings and vibrates when the noise level stays above the threshold.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Play live sound", Modifier.weight(1f))
            Switch(checked = liveAudio, onCheckedChange = { ParentService.setLiveAudio(context, it) })
        }

        Button(
            onClick = { ParentService.stop(context) },
            colors = ButtonDefaults.buttonColors(containerColor = AlarmRed, contentColor = Color.White),
        ) { Text("Stop monitoring") }
    }
}

// --- shared --------------------------------------------------------------------------------

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit, label: String) {
    var visible by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label) },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") }
        },
    )
}

/** Shown while monitoring if the system may still restrict the app in the background. */
@Composable
private fun BatteryWarning() {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(context.isBatteryExempt()) }
    LifecycleResumeEffect(Unit) {
        exempt = context.isBatteryExempt()
        onPauseOrDispose {}
    }
    if (exempt) return
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF5C4400))) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                "Battery saving may stop the monitor in the background. " +
                    "Allow BabyDroid to run without battery restrictions.",
                color = Color.White,
            )
            Spacer(Modifier.height(8.dp))
            Button(onClick = { context.requestBatteryExemption() }) { Text("Allow") }
        }
    }
}

@Composable
private fun StatusLine(ok: Boolean, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.width(12.dp).height(12.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (ok) OkGreen else Color(0xFFFFB224))
        )
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun VideoBox(bitmap: Bitmap?, placeholder: String) {
    val ratio = if (bitmap != null) bitmap.width.toFloat() / bitmap.height else 4f / 3f
    Box(
        Modifier.fillMaxWidth().aspectRatio(ratio)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Video",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            Text(placeholder, color = Color.Gray)
        }
    }
}

private fun Bitmap.rotated(degrees: Int): Bitmap =
    if (degrees == 0) this
    else Bitmap.createBitmap(this, 0, 0, width, height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

private fun Context.isBatteryExempt() =
    getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

/** Opens the system dialog that exempts the app from battery optimisation (Doze, battery saver). */
@SuppressLint("BatteryLife") // a baby monitor must not be suspended in the background
private fun Context.requestBatteryExemption() {
    if (isBatteryExempt()) return
    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { startActivity(request) }.onFailure {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

private fun Context.granted(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
