package com.ryuzee.nexora

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.clickable
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.content.pm.PackageManager
import android.Manifest
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.DisposableEffect

private val Bg = Color(0xFF000000)
private val Panel = Color(0xFF171717)
private val Accent = Color(0xFF8AB4F8)

@Composable
fun NexoraApp(hasCameraPermission: Boolean) {
    val context = LocalContext.current

    var mode by remember { mutableStateOf("PHOTO") }
    var rawEnabled by remember { mutableStateOf(false) }
    var proOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var isRecording by remember { mutableStateOf(false) }
    var videoSavedUri by remember { mutableStateOf<String?>(null) }

    var cameraStatus by remember { mutableStateOf("WAITING") }
    var cameraDetail by remember { mutableStateOf("INITIALIZING") }

    var activeKey by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf("") }
    var healthVersion by remember { mutableIntStateOf(0) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var previewController by remember {
        mutableStateOf<NexoraCameraPreview?>(null)
    }

    val healthStore = remember { CameraHealthStore(context) }
    // Harus selesai sebelum pengontrol kamera dibuat, karena failover butuh daftar lengkap.
    val discovery = remember(hasCameraPermission) {
        if (hasCameraPermission) {
            try {
                CameraDiscovery.discover(context)
            } catch (e: Exception) {
                Discovery(emptyList(), listOf("Deteksi kamera gagal: ${e.message}"))
            }
        } else Discovery(emptyList(), emptyList())
    }
    val lenses = discovery.lenses
    val broken = remember(healthVersion, lenses) {
        lenses.map { it.key }.filter { healthStore.get(it).broken }.toSet()
    }
    val activeLens = lenses.firstOrNull { it.key == activeKey }

    val prefs = remember {
        context.getSharedPreferences("nexora_settings", Context.MODE_PRIVATE)
    }

    var videoResolution by remember { mutableStateOf(prefs.getString("video_resolution", "1080P") ?: "1080P") }
    var videoFps by remember { mutableIntStateOf(prefs.getInt("video_fps", 30)) }
    var videoBitrate by remember { mutableIntStateOf(prefs.getInt("video_bitrate", 16)) }
    var videoCodec by remember { mutableStateOf(prefs.getString("video_codec", "H264") ?: "H264") }
    var stabMode by remember {
        val saved = prefs.getString("stab_mode", null)
        mutableStateOf(StabMode.values().firstOrNull { it.name == saved } ?: StabMode.AUTO)
    }
    var cropPercent by remember { mutableIntStateOf(prefs.getInt("stab_crop", 10)) }
    var controls by remember { mutableStateOf(ManualControls()) }
    var audioLevel by remember { mutableFloatStateOf(-60f) }
    var videoReport by remember { mutableStateOf("") }
    val videoCapability = remember(activeKey, videoCodec, controls.manualExposure) {
        activeLens?.let { VideoSupport.query(context, it, videoCodec, controls.manualExposure) }
            ?: VideoCapability()
    }
    val effectiveMode = VideoPlanner.choose(videoCapability.modes, videoResolution, videoFps)
    val effectiveStab = VideoPlanner.resolveStab(
        stabMode, videoCapability.hasOis, videoCapability.hasEis,
        videoCapability.gyroBlocker == null && effectiveMode?.highSpeed != true
    )

    var audioEnabled by remember { mutableStateOf(prefs.getBoolean("audio_enabled", true)) }
    var audioChannels by remember { mutableIntStateOf(prefs.getInt("audio_channels", 1)) }
    var audioSampleRate by remember { mutableIntStateOf(prefs.getInt("audio_sample_rate", 48000)) }
    var audioBitrate by remember { mutableIntStateOf(prefs.getInt("audio_bitrate", 192000)) }

    var photoQuality by remember { mutableIntStateOf(prefs.getInt("photo_quality", 95)) }
    var photoTimer by remember { mutableIntStateOf(prefs.getInt("photo_timer", 0)) }
    var gridEnabled by remember { mutableStateOf(prefs.getBoolean("grid_enabled", true)) }

    fun persistSettings() {
        prefs.edit()
            .putString("video_resolution", videoResolution)
            .putInt("video_fps", videoFps)
            .putInt("video_bitrate", videoBitrate)
            .putString("video_codec", videoCodec)
            .putString("stab_mode", stabMode.name)
            .putInt("stab_crop", cropPercent)
            .putBoolean("audio_enabled", audioEnabled)
            .putInt("audio_channels", audioChannels)
            .putInt("audio_sample_rate", audioSampleRate)
            .putInt("audio_bitrate", audioBitrate)
            .putInt("photo_quality", photoQuality)
            .putInt("photo_timer", photoTimer)
            .putBoolean("grid_enabled", gridEnabled)
            .apply()
    }

    fun applyCaptureConfig() {
        previewController?.updateVideoConfig(
            NexoraVideoConfig(
                resolution = videoResolution,
                fps = videoFps,
                bitrateMbps = videoBitrate,
                codec = videoCodec,
                stabilization = stabMode,
                cropPercent = cropPercent
            )
        )
        previewController?.updateAudioConfig(
            NexoraAudioConfig(
                enabled = audioEnabled,
                channels = audioChannels,
                sampleRate = audioSampleRate,
                bitrate = audioBitrate
            )
        )
        persistSettings()
    }


    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            previewController?.startRecording()
        } else {
            cameraDetail = "MICROPHONE PERMISSION DENIED"
        }
    }

    val gyroAvailable = remember {
        val sm = context.getSystemService(Context.SENSOR_SERVICE)
                as SensorManager
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    }

    fun setControls(value: ManualControls) {
        controls = value
        previewController?.updateControls(value)
    }

    // Pengaturan manual dan zoom tidak dibawa ke lensa lain.
    LaunchedEffect(activeKey) { setControls(ManualControls()) }

    DisposableEffect(Unit) {
        val lifecycle = (context as? ComponentActivity)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> previewController?.pause()
                Lifecycle.Event.ON_START -> previewController?.resume()
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }

    fun takePhotoWithTimer() {
        if (countdown > 0) return
        previewController?.updatePhotoQuality(photoQuality)
        if (photoTimer == 0) {
            previewController?.takePhoto()
        } else {
            scope.launch {
                for (second in photoTimer downTo 1) {
                    countdown = second
                    delay(1000)
                }
                countdown = 0
                previewController?.takePhoto()
            }
        }
    }

    fun flipCamera() {
        if (isRecording) {
            cameraDetail = "STOP RECORDING BEFORE SWITCHING"
            return
        }
        val target = if (activeLens?.facing == LensFacing.FRONT) {
            FailoverPolicy.primary(lenses)
        } else {
            lenses.firstOrNull { it.facing == LensFacing.FRONT }
        }
        if (target == null) cameraDetail = "FRONT CAMERA NOT FOUND"
        else previewController?.select(target.key)
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Bg,
            surface = Panel,
            primary = Accent,
            onBackground = Color.White,
            onSurface = Color.White
        )
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // GCam-style: preview edge-to-edge, no header card or inset margins.
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black)
            ) {
                if (hasCameraPermission && lenses.isNotEmpty()) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).also { view ->
                                val controller = NexoraCameraPreview(
                                    ctx,
                                    view,
                                    lenses,
                                    healthStore,
                                    onRecordingChanged = { active, uri ->
                                        isRecording = active
                                        if (!active && uri.isNotEmpty()) videoSavedUri = uri
                                    },
                                    onLensChanged = { key, message ->
                                        activeKey = key
                                        notice = message
                                    },
                                    onHealthChanged = { healthVersion++ },
                                    onAudioLevel = { audioLevel = it },
                                    onVideoReport = { videoReport = it }
                                ) { status, detail ->
                                    cameraStatus = status
                                    cameraDetail = detail
                                }
                                previewController = controller
                                controller.updateVideoConfig(
                                    NexoraVideoConfig(
                                        resolution = videoResolution,
                                        fps = videoFps,
                                        bitrateMbps = videoBitrate,
                                        codec = videoCodec,
                                        stabilization = stabMode,
                                        cropPercent = cropPercent
                                    )
                                )
                                controller.updateAudioConfig(
                                    NexoraAudioConfig(
                                        enabled = audioEnabled,
                                        channels = audioChannels,
                                        sampleRate = audioSampleRate,
                                        bitrate = audioBitrate
                                    )
                                )
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )

                    DisposableEffect(Unit) {
                        onDispose {
                            previewController?.close()
                            previewController = null
                        }
                    }
                } else {
                    Text(
                        if (hasCameraPermission) "TIDAK ADA KAMERA TERDETEKSI"
                        else "IZINKAN AKSES KAMERA",
                        color = Color.White,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                if (gridEnabled) {
                    Canvas(Modifier.fillMaxSize()) {
                        val line = Color(0x66FFFFFF)
                        for (i in 1..2) {
                            val x = size.width * i / 3f
                            val y = size.height * i / 3f
                            drawLine(line, Offset(x, 0f), Offset(x, size.height))
                            drawLine(line, Offset(0f, y), Offset(size.width, y))
                        }
                    }
                }

                if (countdown > 0) {
                    Text(
                        "$countdown",
                        color = Color.White,
                        fontSize = 72.sp,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                Row(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(color = Color(0x99000000), shape = RoundedCornerShape(24.dp)) {
                        TextButton(onClick = { diagnosticsOpen = true }) {
                            Text("⌁  ${activeLens?.label ?: "CAMERA"}", color = Color.White, fontSize = 11.sp)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(color = Color(0x99000000), shape = RoundedCornerShape(24.dp)) {
                            TextButton(onClick = { settingsOpen = true }) { Text("⚙", color = Color.White, fontSize = 19.sp) }
                        }
                    }
                }

                Column(
                    Modifier.align(Alignment.TopStart).padding(top = 62.dp, start = 12.dp)
                ) {
                    Surface(
                        color = Color(0xCC000000),
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text(
                            "● $cameraStatus",
                            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            color = Accent,
                            fontSize = 10.sp
                        )
                    }

                    Spacer(Modifier.height(7.dp))

                    Surface(
                        color = Color(0xCC000000),
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text(
                            cameraDetail,
                            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            color = Color.White,
                            fontSize = 10.sp
                        )
                    }

                    if (notice.isNotEmpty()) {
                        Spacer(Modifier.height(7.dp))
                        Surface(
                            color = Color(0xE6FFC857),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                notice,
                                Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                color = Color.Black,
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                Text(
                    if (gyroAvailable) "GYRO: SENSOR AVAILABLE"
                    else "GYRO: NOT AVAILABLE",
                    Modifier.align(Alignment.BottomStart).padding(12.dp),
                    color = if (gyroAvailable) Accent else Color.LightGray,
                    fontSize = 10.sp
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 0.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val rearLenses = LensClassifier.selectable(lenses, LensFacing.BACK, broken)

                rearLenses.forEach { option ->
                    val failed = option.key in broken
                    TextButton(onClick = {
                        if (failed) previewController?.retry(option.key)
                        else previewController?.select(option.key)
                    }) {
                        Text(
                            if (failed) "${option.label} ✕" else option.label,
                            color = when {
                                activeLens?.label == option.label &&
                                    activeLens.facing == option.facing -> Accent
                                failed -> Color.Gray
                                else -> Color.LightGray
                            }
                        )
                    }
                }

                if (rearLenses.isEmpty()) {
                    Text("NO REAR CAMERA", color = Color.Gray, fontSize = 11.sp)
                }
            }

            ZoomBar(controls.zoom, videoCapability.controls.maxZoom) {
                setControls(controls.copy(zoom = it))
            }

            Row(
                Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOf("NIGHT", "PHOTO", "VIDEO", "PRO").forEach { item ->
                    val selected = mode == item
                    Surface(color = if (selected) Color(0xFF3C4043) else Color.Transparent,
                        shape = RoundedCornerShape(24.dp)) {
                        TextButton(onClick = {
                            mode = item
                            if (item != "PHOTO" && item != "PRO") rawEnabled = false
                        }) {
                            Text(item, color = if (selected) Color.White else Color.LightGray,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
            }

            if (mode == "PHOTO" || mode == "PRO") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("RAW + DNG", color = Color.White)
                        Text(
                            "Belum aktif di versi ini",
                            color = Color.Gray,
                            fontSize = 10.sp
                        )
                    }
                    Switch(
                        checked = rawEnabled,
                        onCheckedChange = { rawEnabled = it },
                        enabled = false
                    )
                }
            } else if (mode == "VIDEO") {
                val modeText = effectiveMode?.let { "${it.resolution} ${it.fps} FPS" } ?: "TIDAK DIDUKUNG"
                Text(
                    "$modeText • $videoCodec • ${effectiveStab.title}" +
                        if (audioEnabled) " • AAC" else " • TANPA AUDIO",
                    color = Color.White,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(top = 6.dp, bottom = 4.dp)
                )
                val availableRates = videoCapability.modes
                    .filter { it.resolution == videoResolution }
                    .map { it.fps }.distinct().sorted()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    availableRates.filter { it in listOf(24, 30, 60, 120) }.forEach { rate ->
                        val selected = videoFps == rate
                        Surface(color = if (selected) Color(0xFF3C4043) else Color.Transparent,
                            shape = RoundedCornerShape(18.dp)) {
                            TextButton(onClick = { videoFps = rate; applyCaptureConfig() },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)) {
                                Text("$rate FPS", color = if (selected) Accent else Color.LightGray, fontSize = 11.sp)
                            }
                        }
                    }
                    TextButton(onClick = { settingsOpen = true }) { Text("⚙", color = Color.LightGray) }
                }
                if (isRecording && audioEnabled) AudioMeter(audioLevel)
                if (isRecording && effectiveStab == StabMode.GYRO) {
                    Text(
                        "Preview menampilkan gambar asli. Yang distabilkan adalah file rekaman.",
                        color = Color.Gray,
                        fontSize = 9.sp
                    )
                }
            }

            if (mode == "NIGHT") {
                Text(
                    "Night mode belum aktif. Foto diambil seperti mode PHOTO.",
                    color = Color.Gray,
                    fontSize = 10.sp
                )
            }

            if (mode == "PHOTO" || mode == "PRO" || mode == "NIGHT") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                        try {
                            val picker = Intent(Intent.ACTION_GET_CONTENT).apply {
                                type = "image/*"
                            }
                            context.startActivity(Intent.createChooser(picker, "Pilih foto"))
                        } catch (_: Exception) {
                            cameraDetail = "GALLERY APP NOT AVAILABLE"
                        }
                    }) {
                        Text("GALLERY", color = Color.LightGray, fontSize = 10.sp)
                    }
                    Button(
                        onClick = { takePhotoWithTimer() },
                        enabled = hasCameraPermission && cameraStatus == "LIVE",
                        shape = RoundedCornerShape(50),
                        modifier = Modifier.size(76.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent,
                            contentColor = Color.Black,
                            disabledContainerColor = Color.DarkGray
                        ),
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text("●", fontSize = 30.sp)
                    }
                    TextButton(onClick = { flipCamera() }) {
                        Text("FLIP", color = Color.LightGray, fontSize = 10.sp)
                    }
                }
                Text(
                    "TAP SHUTTER TO CAPTURE",
                    color = Color.Gray,
                    fontSize = 9.sp
                )
            } else if (mode == "VIDEO") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                        try {
                            val picker = Intent(Intent.ACTION_GET_CONTENT).apply { type = "video/*" }
                            context.startActivity(Intent.createChooser(picker, "Pilih video"))
                        } catch (_: Exception) { cameraDetail = "GALLERY NOT AVAILABLE" }
                    }) { Text("GALLERY", color = Color.LightGray, fontSize = 10.sp) }

                    Button(
                        onClick = {
                            if (isRecording) {
                                previewController?.stopRecording()
                            } else if (
                                ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                            ) {
                                applyCaptureConfig()
                                previewController?.startRecording()
                            } else {
                                audioPermissionLauncher.launch(
                                    Manifest.permission.RECORD_AUDIO
                                )
                            }
                        },
                        enabled = hasCameraPermission && (cameraStatus == "LIVE" || isRecording),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier.size(76.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRecording) Color(0xFFFF5252) else Accent,
                            contentColor = Color.Black,
                            disabledContainerColor = Color.DarkGray
                        ),
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text(if (isRecording) "■" else "●", fontSize = 30.sp)
                    }

                    TextButton(onClick = { flipCamera() }) { Text("FLIP", color = Color.LightGray, fontSize = 10.sp) }
                }
                Text(
                    if (isRecording) "● RECORDING — TAP RED BUTTON TO STOP"
                    else "TAP RED BUTTON TO START RECORDING",
                    color = if (isRecording) Color(0xFFFF5252) else Color.Gray,
                    fontSize = 9.sp
                )
                videoSavedUri?.let {
                    Text("VIDEO SAVED • DCIM/NEXORA", color = Accent, fontSize = 9.sp)
                    if (videoReport.isNotEmpty()) {
                        Text(videoReport, color = Color.LightGray, fontSize = 9.sp)
                    }
                }
            }

            OutlinedButton(
                onClick = { proOpen = !proOpen },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = Accent
                )
            ) {
                Text(if (proOpen) "TUTUP KONTROL PRO" else "BUKA KONTROL PRO")
            }

            if (proOpen) {
                ProPanel(videoCapability.controls, controls) { setControls(it) }
            }
        }

        if (diagnosticsOpen) {
            DiagnosticsDialog(
                discovery = discovery,
                store = healthStore,
                healthVersion = healthVersion,
                activeKey = activeKey,
                status = cameraStatus,
                detail = cameraDetail,
                busy = isRecording,
                onUse = { previewController?.select(it) },
                onRetry = { previewController?.retry(it) },
                onTestAll = { previewController?.testAll() },
                onDismiss = { diagnosticsOpen = false },
                videoInfo = describeVideo(activeLens, videoCapability, healthStore.lastVideoReport)
            )
        }

        if (settingsOpen) {
            Dialog(
                onDismissRequest = {
                    persistSettings()
                    settingsOpen = false
                },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.88f),
                    shape = RoundedCornerShape(24.dp),
                    color = Panel
                ) {
                    Column(
                        Modifier.padding(18.dp).verticalScroll(rememberScrollState())
                    ) {
                        Text("NEXORA SETTINGS", color = Accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("CAPTURE CONFIGURATION", color = Color.Gray, fontSize = 10.sp)
                        Spacer(Modifier.height(18.dp))

                        Text("PHOTO", color = Accent, fontWeight = FontWeight.Bold)
                        SettingChoice("JPEG quality", "$photoQuality%", listOf("85%", "90%", "95%", "100%")) {
                            photoQuality = it.removeSuffix("%").toInt()
                            previewController?.updatePhotoQuality(photoQuality)
                            persistSettings()
                        }
                        SettingChoice("Timer", if (photoTimer == 0) "OFF" else "${photoTimer}s",
                            listOf("OFF", "3s", "5s", "10s")) {
                            photoTimer = if (it == "OFF") 0 else it.removeSuffix("s").toInt()
                            persistSettings()
                        }
                        SettingToggle("Composition grid", gridEnabled) {
                            gridEnabled = it; persistSettings()
                        }
                        Text("RAW/DNG and multi-frame HDR require the dedicated capture pipeline; they are not enabled by this UI yet.",
                            color = Color.Gray, fontSize = 10.sp)

                        HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Color.DarkGray)

                        Text("VIDEO", color = Accent, fontWeight = FontWeight.Bold)
                        val modes = videoCapability.modes
                        val resolutions = modes.map { it.resolution }.distinct()
                        if (modes.isEmpty()) {
                            Text("Daftar mode muncul setelah kamera aktif.", color = Color.Gray, fontSize = 10.sp)
                        } else {
                            SettingChoice("Resolution", videoResolution, resolutions) {
                                videoResolution = it; applyCaptureConfig()
                            }
                            val rates = modes.filter { it.resolution == videoResolution }
                                .map { it.fps }.distinct().sorted().map { "${it} FPS" }
                            SettingChoice("Frame rate", "$videoFps FPS", rates) {
                                videoFps = it.substringBefore(" ").toInt(); applyCaptureConfig()
                            }
                            effectiveMode?.let {
                                if (it.resolution != videoResolution || it.fps != videoFps) {
                                    Text(
                                        "Tidak didukung lensa ini. Yang dipakai: ${it.resolution} ${it.fps} FPS",
                                        color = Color(0xFFFFC857), fontSize = 10.sp
                                    )
                                }
                            }
                        }
                        SettingChoice("Video bitrate", "$videoBitrate Mbps",
                            listOf("8 Mbps", "12 Mbps", "16 Mbps", "24 Mbps", "35 Mbps", "50 Mbps", "80 Mbps")) {
                            videoBitrate = it.substringBefore(" ").toInt(); applyCaptureConfig()
                        }
                        SettingChoice("Video codec", videoCodec, videoCapability.codecs) {
                            videoCodec = it; applyCaptureConfig()
                        }

                        HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Color.DarkGray)
                        Text("STABILIZATION", color = Accent, fontWeight = FontWeight.Bold)
                        SettingChoice("Mode", stabMode.title, videoCapability.stabModes.map { it.title }) { picked ->
                            stabMode = StabMode.values().first { it.title == picked }
                            applyCaptureConfig()
                        }
                        Text("Dipakai: ${effectiveStab.title}", color = Color.Gray, fontSize = 10.sp)
                        if (effectiveStab == StabMode.GYRO) {
                            SettingChoice("Crop margin", "$cropPercent%", listOf("5%", "10%", "15%", "20%")) {
                                cropPercent = it.removeSuffix("%").toInt(); applyCaptureConfig()
                            }
                        }
                        videoCapability.gyroBlocker?.let {
                            Text("GYRO EIS tidak tersedia: $it", color = Color.Gray, fontSize = 10.sp)
                        }

                        HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Color.DarkGray)

                        Text("AUDIO", color = Accent, fontWeight = FontWeight.Bold)
                        SettingToggle("Record audio", audioEnabled) {
                            audioEnabled = it; applyCaptureConfig()
                        }
                        SettingChoice("Channel", if (audioChannels == 1) "MONO" else "STEREO",
                            listOf("MONO", "STEREO")) {
                            audioChannels = if (it == "MONO") 1 else 2
                            applyCaptureConfig()
                        }
                        SettingChoice("Sample rate", "${audioSampleRate / 1000.0} kHz",
                            listOf("44.1 kHz", "48.0 kHz")) {
                            audioSampleRate = if (it.startsWith("44.1")) 44100 else 48000
                            applyCaptureConfig()
                        }
                        SettingChoice("Audio bitrate", "${audioBitrate / 1000} kbps",
                            listOf("64 kbps", "96 kbps", "128 kbps", "192 kbps", "256 kbps", "320 kbps")) {
                            audioBitrate = it.substringBefore(" ").toInt() * 1000
                            applyCaptureConfig()
                        }
                        Text("Stereo recording depends on the device microphone input path. The app requests two channels; hardware may still provide mono.",
                            color = Color.Gray, fontSize = 10.sp)

                        HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Color.DarkGray)

                        Text("CAMERAS", color = Accent, fontWeight = FontWeight.Bold)
                        OutlinedButton(
                            onClick = {
                                persistSettings()
                                settingsOpen = false
                                diagnosticsOpen = true
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("CAMERA DIAGNOSTICS & FAILOVER", color = Accent, fontSize = 11.sp)
                        }

                        HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Color.DarkGray)
                        Text("ADVANCED", color = Accent, fontWeight = FontWeight.Bold)
                        Text("Camera2 sensor capabilities, RAW support, manual controls and computational HDR will be added with their respective capture implementations.",
                            color = Color.Gray, fontSize = 11.sp)

                        Button(
                            onClick = {
                                applyCaptureConfig()
                                settingsOpen = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black)
                        ) {
                            Text("SAVE SETTINGS")
                        }
                    }
                }
            }
        }
    }
}


private fun describeVideo(lens: Lens?, capability: VideoCapability, lastReport: String?): String =
    buildString {
        appendLine("VIDEO lensa ${lens?.label ?: "-"} (ID ${lens?.openId ?: "-"})")
        capability.modes.groupBy { it.resolution }.forEach { (resolution, modes) ->
            appendLine("$resolution: " + modes.joinToString { "${it.fps}" + if (it.highSpeed) "hs" else "" })
        }
        appendLine("Codec: ${capability.codecs.joinToString()} • OIS: ${capability.hasOis} • EIS: ${capability.hasEis}")
        appendLine("Gyro EIS: ${capability.gyroBlocker ?: "bisa dipakai"}")
        appendLine("Rekaman terakhir: ${lastReport ?: "-"}")
    }

@Composable
private fun SettingChoice(
    title: String,
    current: String,
    options: List<String>,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = Color.White, modifier = Modifier.weight(1f), fontSize = 13.sp)
        Box {
            OutlinedButton(onClick = { expanded = true }) {
                Text(current, color = Accent, fontSize = 11.sp)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option) },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingToggle(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = Color.White, modifier = Modifier.weight(1f), fontSize = 13.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
