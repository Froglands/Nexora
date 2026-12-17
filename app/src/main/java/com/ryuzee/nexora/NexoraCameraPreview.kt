package com.ryuzee.nexora

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Camera2 preview, foto, video, dan failover antar lensa.
 *
 * Semua status kamera diubah hanya di thread [worker]. Setiap percobaan membuka
 * lensa punya [token] sendiri, sehingga callback yang terlambat diabaikan.
 */
class NexoraCameraPreview(
    private val context: Context,
    private val textureView: TextureView,
    private val lenses: List<Lens>,
    private val store: CameraHealthStore,
    private val onPhotoSaved: (String) -> Unit = {},
    private val onRecordingChanged: (Boolean, String) -> Unit = { _, _ -> },
    private val onLensChanged: (String?, String) -> Unit = { _, _ -> },
    private val onHealthChanged: () -> Unit = {},
    private val onAudioLevel: (Float) -> Unit = {},
    private val onVideoReport: (String) -> Unit = {},
    private val onStatus: (String, String) -> Unit
) : TextureView.SurfaceTextureListener {

    private enum class Phase { IDLE, OPENING, CONFIGURING, WAITING_FRAME, LIVE, WAITING_EXTERNAL }

    private val worker = HandlerThread("NexoraCamera").apply { start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executor { handler.post(it) }
    private val closed = AtomicBoolean(false)
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    @Volatile private var deviceOrientation = 0
    @Volatile private var videoConfig = NexoraVideoConfig()
    @Volatile private var audioConfig = NexoraAudioConfig()
    @Volatile private var photoQuality = 95
    @Volatile private var recording = false

    // Rantai failover
    private var selectionKey: String? = null
    private var manualSelection = false
    private var wanted: Lens? = null
    private var chain: List<Lens> = emptyList()
    private var chainIndex = 0
    private val deadOpenIds = mutableSetOf<String>()
    private var testing = false
    private var paused = false

    // Percobaan yang sedang berjalan
    private var token = 0
    private var phase = Phase.IDLE
    private var phaseSince = 0L
    private var lens: Lens? = null
    private var reducedConfig = false
    private var serviceRetried = false
    private var stallRetried = false
    private var frameCount = 0
    private var lastFrameAt = 0L
    private var captureFailures = 0
    private var captureInProgress = false

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var previewRequest: CaptureRequest? = null
    private var controls = ManualControls()

    // Rekaman
    private var recorder: VideoRecorder? = null
    private var stabilizer: GyroStabilizer? = null
    private var recordInfo = ""
    private var startingRecording = false
    private var cancelPending: (() -> Unit)? = null
    private var submitRecordRequest: (() -> Unit)? = null

    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            deviceOrientation = ((orientation + 45) / 90 * 90) % 360
        }
    }

    /** Kamera yang tadinya dipakai aplikasi lain sudah bebas lagi. */
    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (phase == Phase.WAITING_EXTERNAL && cameraId == lens?.openId) startChain()
        }
    }

    private val watchdog = Runnable {
        val current = lens ?: return@Runnable
        if (phase == Phase.OPENING || phase == Phase.CONFIGURING || phase == Phase.WAITING_FRAME) {
            fail(
                current,
                HealthState.INIT_FAILED,
                when (phase) {
                    Phase.OPENING -> "Tidak merespons saat dibuka"
                    Phase.CONFIGURING -> "Tidak merespons saat menyiapkan sesi"
                    else -> "Tidak menghasilkan frame"
                },
                openStage = phase == Phase.OPENING
            )
        }
    }

    private val stallMonitor = object : Runnable {
        override fun run() {
            val current = lens
            if (current != null && phase == Phase.LIVE && !captureInProgress &&
                SystemClock.elapsedRealtime() - lastFrameAt > STALL_TIMEOUT_MS
            ) {
                if (!stallRetried) {
                    stallRetried = true
                    postStatus("RECOVERY", "PREVIEW BERHENTI, MEMBUKA ULANG ${current.label}")
                    attempt(chainIndex)
                } else {
                    fail(current, HealthState.HARDWARE_ERROR, "Preview berhenti berulang kali", false)
                }
            }
            handler.postDelayed(this, 2000)
        }
    }

    init {
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        store.recoverFromCrash()
        manager.registerAvailabilityCallback(availability, handler)
        textureView.surfaceTextureListener = this
        handler.post {
            startChain()
            handler.postDelayed(stallMonitor, 2000)
        }
    }

    // ---------- API untuk UI ----------

    fun select(key: String) = post {
        if (recording) return@post postStatus("RECORDING", "HENTIKAN REKAMAN SEBELUM GANTI LENSA")
        if (testing) return@post
        if (key == lens?.key && phase == Phase.LIVE) return@post
        selectionKey = key
        manualSelection = true
        startChain()
    }

    /** Lupakan kegagalan sebelumnya lalu coba lensa ini lagi. */
    fun retry(key: String) = post {
        if (recording || testing) return@post
        store.clear(key)
        notifyHealth()
        selectionKey = key
        manualSelection = true
        startChain()
    }

    /** Buka setiap lensa satu per satu dan catat hasilnya. */
    fun testAll() = post {
        if (recording) return@post postStatus("RECORDING", "HENTIKAN REKAMAN SEBELUM MENGUJI")
        if (testing || paused || !textureView.isAvailable) return@post
        testing = true
        chain = lenses.filter { it.role != LensRole.DEPTH }
        deadOpenIds.clear()
        attempt(0)
    }

    fun pause() = post {
        paused = true
        testing = false
        // Kalau sudah lama menggantung saat dibuka, biarkan penanda crash.
        val hanging = (phase == Phase.OPENING || phase == Phase.CONFIGURING) &&
            SystemClock.elapsedRealtime() - phaseSince > 2000
        release()
        if (!hanging) store.endAttempt()
    }

    fun resume() = post {
        if (!paused) return@post
        paused = false
        startChain()
    }

    fun updateVideoConfig(config: NexoraVideoConfig) {
        if (recording) return postStatus("RECORDING", "STOP RECORDING BEFORE CHANGING SETTINGS")
        videoConfig = config
    }

    fun updateAudioConfig(config: NexoraAudioConfig) {
        if (recording) return postStatus("RECORDING", "STOP RECORDING BEFORE CHANGING AUDIO")
        audioConfig = config.copy(
            channels = config.channels.coerceIn(1, 2),
            sampleRate = config.sampleRate.coerceIn(8000, 48000),
            bitrate = config.bitrate.coerceIn(64000, 320000)
        )
    }

    fun updatePhotoQuality(quality: Int) {
        photoQuality = quality.coerceIn(50, 100)
    }

    fun updateControls(value: ManualControls) = post {
        controls = value
        if (recording) {
            stabilizer?.setZoom(value.zoom)
            submitRecordRequest?.invoke()
        } else if (!startingRecording && phase == Phase.LIVE) {
            submitPreview()
        }
    }

    fun startRecording() = post { beginRecording() }

    fun stopRecording() = post {
        if (!recording) return@post
        val device = camera
        finishRecording()
        session?.close()
        session = null
        val current = lens
        if (device != null && current != null) startSession(current, token)
    }

    fun takePhoto() = post { captureStill() }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        orientationListener.disable()
        manager.unregisterAvailabilityCallback(availability)
        handler.post {
            handler.removeCallbacks(stallMonitor)
            release()
            store.endAttempt()
            // Beri waktu callback openCamera yang masih di jalan untuk menutup perangkatnya.
            handler.postDelayed({ worker.quitSafely() }, 10_000)
        }
    }

    // ---------- Failover ----------

    private fun post(block: () -> Unit) {
        if (!closed.get()) handler.post { if (!closed.get()) block() }
    }

    private fun postStatus(state: String, detail: String) {
        mainHandler.post { if (!closed.get()) onStatus(state, detail) }
    }

    private fun notifyHealth() {
        mainHandler.post { if (!closed.get()) onHealthChanged() }
    }

    private fun notifyLens(key: String?, notice: String) {
        mainHandler.post { if (!closed.get()) onLensChanged(key, notice) }
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun startChain() {
        if (closed.get() || paused || !textureView.isAvailable) return
        if (!hasPermission(Manifest.permission.CAMERA)) {
            return postStatus("PERMISSION", "CAMERA PERMISSION REQUIRED")
        }
        testing = false
        val broken = lenses.map { it.key }.filter { store.get(it).broken }.toSet()
        wanted = lenses.firstOrNull { it.key == selectionKey } ?: FailoverPolicy.primary(lenses)
        chain = FailoverPolicy.order(
            lenses, wanted?.key, store.preferredBackup, broken,
            includeRequested = manualSelection,
            autoFailover = store.autoFailover
        )
        // Paksa coba lensa rusak hanya sekali, tepat setelah pengguna memilihnya.
        manualSelection = false
        deadOpenIds.clear()
        serviceRetried = false
        stallRetried = false
        attempt(0)
    }

    private fun attempt(index: Int) {
        release()
        chainIndex = index
        val next = chain.getOrNull(index) ?: return endOfChain()
        if (next.openId in deadOpenIds) {
            if (testing) {
                store.set(next.key, HealthState.INIT_FAILED, "Kamera ID ${next.openId} gagal dibuka")
                notifyHealth()
            }
            return attempt(index + 1)
        }

        lens = next
        reducedConfig = false
        captureFailures = 0
        val myToken = token
        enter(Phase.OPENING, OPEN_TIMEOUT_MS)
        store.beginAttempt(next.key)
        if (testing) postStatus("TESTING", "MENGUJI ${index + 1}/${chain.size}: ${next.label}")
        else postStatus("CONNECTING", "MEMBUKA ${next.label} (ID ${next.openId})")

        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (closed.get() || myToken != token) return device.close()
                camera = device
                startSession(next, myToken)
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                if (myToken == token) external(next, "Kamera diambil sistem atau aplikasi lain")
            }

            override fun onError(device: CameraDevice, error: Int) {
                val opening = phase == Phase.OPENING
                device.close()
                if (myToken != token) return
                when (error) {
                    ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE ->
                        external(next, "Sedang dipakai aplikasi lain")
                    ERROR_CAMERA_DISABLED -> external(next, "Kamera dinonaktifkan kebijakan perangkat")
                    ERROR_CAMERA_SERVICE -> serviceError(next)
                    else -> fail(next, HealthState.HARDWARE_ERROR, "Camera device error", opening)
                }
            }
        }

        // openCamera bisa memblokir kalau HAL bermasalah, jadi jangan di thread worker
        // supaya watchdog tetap jalan.
        Thread {
            try {
                manager.openCamera(next.openId, callback, handler)
            } catch (e: Exception) {
                post { if (myToken == token) openFailed(next, e) }
            }
        }.start()
    }

    private fun openFailed(target: Lens, e: Exception) {
        val reason = (e as? CameraAccessException)?.reason
        when (reason) {
            CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE ->
                external(target, "Sedang dipakai aplikasi lain")
            CameraAccessException.CAMERA_DISABLED ->
                external(target, "Kamera dinonaktifkan kebijakan perangkat")
            CameraAccessException.CAMERA_ERROR ->
                fail(target, HealthState.HARDWARE_ERROR, e.message ?: "Camera error", true)
            else ->
                fail(target, HealthState.INIT_FAILED, e.message ?: e.javaClass.simpleName, true)
        }
    }

    /** Camera service bermasalah: bukan salah lensa, kecuali terulang di lensa yang sama. */
    private fun serviceError(target: Lens) {
        if (serviceRetried) {
            serviceRetried = false
            return fail(target, HealthState.INIT_FAILED, "Camera service error berulang", true)
        }
        serviceRetried = true
        release()
        postStatus("RECOVERY", "CAMERA SERVICE ERROR, MENCOBA LAGI")
        val myToken = token
        handler.postDelayed({ if (myToken == token && !paused) attempt(chainIndex) }, 1500)
    }

    /** Gangguan dari luar: lensa tidak dianggap rusak. */
    private fun external(target: Lens, reason: String) {
        store.endAttempt()
        store.set(target.key, HealthState.UNAVAILABLE, reason)
        notifyHealth()
        if (testing) return attempt(chainIndex + 1)
        // Lensa cadangan atau tersembunyi yang menolak dibuka: lanjut ke kandidat lain.
        if ((chainIndex > 0 || target.source == LensSource.HIDDEN) && chainIndex + 1 < chain.size) {
            return attempt(chainIndex + 1)
        }
        release()
        lens = target
        phase = Phase.WAITING_EXTERNAL
        postStatus("UNAVAILABLE", reason.uppercase(Locale.US))
    }

    private fun fail(target: Lens, state: HealthState, reason: String, openStage: Boolean) {
        store.endAttempt()
        store.set(target.key, state, reason)
        notifyHealth()
        if (openStage) deadOpenIds += target.openId
        serviceRetried = false
        stallRetried = false
        if (!testing) postStatus("FAILOVER", "${target.label}: ${reason.uppercase(Locale.US)}")
        attempt(chainIndex + 1)
    }

    private fun endOfChain() {
        if (testing) {
            testing = false
            notifyLens(null, "Uji kamera selesai")
            return startChain()
        }
        lens = null
        notifyLens(null, "Tidak ada lensa yang bisa dipakai. Buka Diagnostics.")
        postStatus("ERROR", "NO CAMERA AVAILABLE")
    }

    private fun enter(next: Phase, timeoutMs: Long) {
        phase = next
        phaseSince = SystemClock.elapsedRealtime()
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, timeoutMs)
    }

    private fun onFrame(myToken: Int) {
        if (myToken != token) return
        lastFrameAt = SystemClock.elapsedRealtime()
        if (phase != Phase.WAITING_FRAME || ++frameCount < FRAMES_TO_CONFIRM) return

        val current = lens ?: return
        handler.removeCallbacks(watchdog)
        phase = Phase.LIVE
        store.endAttempt()
        if (reducedConfig) {
            store.set(current.key, HealthState.LIMITED, "Hanya berjalan dengan resolusi foto lebih kecil")
        } else {
            store.set(current.key, HealthState.WORKING)
        }
        notifyHealth()

        if (testing) {
            handler.postDelayed({ if (myToken == token && testing) attempt(chainIndex + 1) }, 500)
            return
        }
        val target = wanted
        val notice = if (target != null && target.key != current.key) {
            val name = if (target.isMain) "Kamera utama" else "Lensa ${target.label}"
            "$name tidak tersedia, memakai ${current.label}"
        } else ""
        notifyLens(current.key, notice)
        postStatus("LIVE", "${current.label} • ID ${current.openId}")
    }

    // ---------- Sesi ----------

    private fun characteristics(target: Lens) =
        manager.getCameraCharacteristics(target.physicalId ?: target.openId)

    private fun previewRequestFor(device: CameraDevice, target: Lens, preview: Surface): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(preview)
        CameraControls.apply(builder, characteristics(target), target, controls, video = false)
        return builder.build()
    }

    private fun submitPreview() {
        val device = camera ?: return
        val active = session ?: return
        val preview = previewSurface ?: return
        val current = lens ?: return
        try {
            val request = previewRequestFor(device, current, preview)
            previewRequest = request
            active.setRepeatingRequest(request, frameCallback(token), handler)
        } catch (e: Exception) {
            postStatus("LIVE", "PENGATURAN DITOLAK KAMERA: ${e.message}")
        }
    }

    private fun createSession(
        device: CameraDevice,
        target: Lens,
        surfaces: List<Surface>,
        callback: CameraCaptureSession.StateCallback,
        type: Int = SessionConfiguration.SESSION_REGULAR
    ) {
        val outputs = surfaces.map { surface ->
            OutputConfiguration(surface).apply { target.physicalId?.let { setPhysicalCameraId(it) } }
        }
        device.createCaptureSession(
            SessionConfiguration(type, outputs, executor, callback)
        )
    }

    private fun frameCallback(myToken: Int) = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (timestamp != null) {
                stabilizer?.onCaptureResult(
                    timestamp,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)
                )
            }
            onFrame(myToken)
        }
    }

    private fun choosePreviewSize(sizes: Array<Size>?): Size {
        val list = sizes?.filter { it.width <= 1920 && it.height <= 1080 }.orEmpty()
        if (list.isEmpty()) return Size(1280, 720)
        val ratio = textureView.width.coerceAtLeast(1).toDouble() / max(1, textureView.height)
        return list.minByOrNull {
            val r = it.width.toDouble() / it.height
            min(abs(r - ratio), abs(r - 1.0 / ratio)) * 4.0 +
                abs(it.width.toDouble() * it.height - 1280.0 * 720.0) / (1280.0 * 720.0)
        } ?: list.first()
    }

    private fun chooseJpegSize(sizes: Array<Size>?, reduced: Boolean): Size =
        sizes?.filter { !reduced || it.width.toLong() * it.height <= 1920L * 1440L }
            ?.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(1280, 720)

    private fun startSession(target: Lens, myToken: Int) {
        val device = camera ?: return
        val texture = textureView.surfaceTexture ?: return release()
        try {
            val map = characteristics(target).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewSize = choosePreviewSize(map?.getOutputSizes(SurfaceTexture::class.java))
            val jpegSize = chooseJpegSize(map?.getOutputSizes(ImageFormat.JPEG), reducedConfig)

            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface?.release()
            val preview = Surface(texture)
            previewSurface = preview

            imageReader?.close()
            val reader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ source ->
                val image = try { source.acquireNextImage() } catch (_: Exception) { null }
                if (image != null) {
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        saveJpeg(bytes)
                    } finally {
                        image.close()
                    }
                }
            }, handler)

            val request = previewRequestFor(device, target, preview)
            previewRequest = request

            frameCount = 0
            enter(Phase.CONFIGURING, FRAME_TIMEOUT_MS)
            createSession(device, target, listOf(preview, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(configured: CameraCaptureSession) {
                        if (closed.get() || myToken != token) return configured.close()
                        session = configured
                        try {
                            enter(Phase.WAITING_FRAME, FRAME_TIMEOUT_MS)
                            configured.setRepeatingRequest(request, frameCallback(myToken), handler)
                        } catch (e: Exception) {
                            sessionFailed(target, myToken, "Permintaan preview ditolak")
                        }
                    }

                    override fun onConfigureFailed(failed: CameraCaptureSession) {
                        failed.close()
                        sessionFailed(target, myToken, "Sesi kamera gagal dikonfigurasi")
                    }
                })
        } catch (e: Exception) {
            sessionFailed(target, myToken, e.message ?: "Tidak bisa memulai kamera")
        }
    }

    /** Coba sekali lagi dengan konfigurasi lebih ringan sebelum menyerah. */
    private fun sessionFailed(target: Lens, myToken: Int, reason: String) {
        if (myToken != token) return
        if (!reducedConfig) {
            reducedConfig = true
            startSession(target, myToken)
        } else {
            fail(target, HealthState.INIT_FAILED, reason, false)
        }
    }

    private fun release() {
        token++
        phase = Phase.IDLE
        handler.removeCallbacks(watchdog)
        finishRecording()
        cancelPending?.invoke()
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { camera?.close() } catch (_: Exception) {}
        camera = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        previewRequest = null
        captureInProgress = false
    }

    // ---------- Video ----------

    private val statsTicker = object : Runnable {
        override fun run() {
            val video = recorder ?: return
            if (!recording) return
            val stats = video.stats
            var text = String.format(
                Locale.US, "%s • %.1f FPS • drop %d",
                recordInfo, stats.actualFps, stats.dropped
            )
            stabilizer?.stats()?.let {
                text += String.format(
                    Locale.US, "\ncrop %d%% • proses %.1f ms • tunda %d frame • gyro %d Hz • terpotong %d%%%s",
                    it.cropPercent, it.latencyMs, it.delayFrames, it.gyroHz, it.clippedPercent,
                    if (it.exactClock) "" else " • sinkron waktu perkiraan"
                )
            }
            postStatus("RECORDING", text)
            handler.postDelayed(this, 1000)
        }
    }

    private fun applyStabilization(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        target: Lens,
        mode: StabMode
    ) {
        val physicalId = target.physicalId
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.toSet().orEmpty()
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.toSet().orEmpty()

        // On logical multi-camera devices, the selected output may be routed to a
        // physical camera. In that case stabilization keys must be sent as physical
        // request keys; builder.set() only configures the logical camera request.
        val eis = if (mode == StabMode.EIS) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        if (eis in eisModes) {
            if (physicalId != null && Build.VERSION.SDK_INT >= 28) {
                builder.setPhysicalCameraKey(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eis, physicalId
                )
            } else {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eis)
            }
        }

        // OIS and EIS are mutually exclusive here. Disable OIS for gyro/EIS so
        // gyro integration does not fight with lens-shift compensation.
        val ois = if (mode == StabMode.OIS) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        if (ois in oisModes) {
            if (physicalId != null && Build.VERSION.SDK_INT >= 28) {
                builder.setPhysicalCameraKey(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, ois, physicalId
                )
            } else {
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, ois)
            }
        }
    }

    private fun beginRecording() {
        if (recording || startingRecording) return
        val audio = audioConfig
        if (audio.enabled && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
            return postStatus("LIVE", "MICROPHONE PERMISSION REQUIRED")
        }
        val device = camera
        val current = lens
        var preview = previewSurface
        if (device == null || current == null || preview == null || session == null || phase != Phase.LIVE) {
            return postStatus("WAITING", "CAMERA NOT READY")
        }

        val config = videoConfig
        val manual = controls.manualExposure
        var codec = config.codec
        var capability = VideoSupport.query(context, current, codec, manual)
        if (codec !in capability.codecs) {
            codec = capability.codecs.first()
            capability = VideoSupport.query(context, current, codec, manual)
        }
        val mode = VideoPlanner.choose(capability.modes, config.resolution, config.fps)
            ?: return postStatus("LIVE", "TIDAK ADA MODE VIDEO YANG DIDUKUNG LENSA INI")
        val stab = VideoPlanner.resolveStab(
            config.stabilization, capability.hasOis, capability.hasEis,
            capability.gyroBlocker == null && !mode.highSpeed
        )
        val encoder = VideoSupport.encoderName(codec, mode.width, mode.height, mode.fps)
            ?: return postStatus("LIVE", "ENCODER TIDAK MENDUKUNG KOMBINASI INI")

        val myToken = token
        var video: VideoRecorder? = null
        var gyro: GyroStabilizer? = null
        var done = false

        fun cleanup() {
            if (done) return
            done = true
            startingRecording = false
            cancelPending = null
            gyro?.release()
            stabilizer = null
            video?.stop(false)
        }

        fun abort(message: String) {
            if (done) return
            cleanup()
            postStatus("LIVE", message)
            if (myToken == token) {
                session?.close()
                session = null
                startSession(current, myToken)
            }
        }

        startingRecording = true
        cancelPending = { cleanup() }
        try {
            val chars = characteristics(current)
            val output = VideoRecorder(
                context, mode.width, mode.height, mode.fps, config.bitrateMbps.coerceIn(4, 100),
                encoder, codec, audio, rotationFor(chars)
            ) { level -> mainHandler.post { if (!closed.get()) onAudioLevel(level) } }
            video = output
            output.prepare()

            var cameraTarget = output.inputSurface
            if (stab == StabMode.GYRO) {
                val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    ?: throw IllegalStateException("Ukuran sensor tidak diketahui")
                val focalPx = current.raw.focalMm.toDouble() *
                    max(mode.width, mode.height) / max(sensor.width, sensor.height) *
                    (current.zoomRatio ?: 1f)
                val pipeline = GyroStabilizer(
                    context, output.inputSurface, mode.width, mode.height,
                    chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                    focalPx, config.cropPercent.coerceIn(5, 20), mode.fps,
                    chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                        CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                )
                gyro = pipeline
                pipeline.start()
                pipeline.setZoom(controls.zoom)
                cameraTarget = pipeline.inputSurface
                stabilizer = pipeline
            }

            session?.close()
            session = null
            if (mode.highSpeed) {
                // Sesi high speed mewajibkan preview berukuran sama dengan video.
                val texture = textureView.surfaceTexture
                    ?: throw IllegalStateException("Preview tidak tersedia")
                texture.setDefaultBufferSize(mode.width, mode.height)
                previewSurface?.release()
                preview = Surface(texture)
                previewSurface = preview
            }
            val previewTarget: Surface = preview!!
            lastFrameAt = SystemClock.elapsedRealtime()

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (done) return configured.close()
                    if (closed.get() || myToken != token) {
                        configured.close()
                        return cleanup()
                    }
                    try {
                        val submit = {
                            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            builder.addTarget(previewTarget)
                            builder.addTarget(cameraTarget)
                            CameraControls.apply(
                                builder, chars, current, controls, video = true,
                                fpsRange = FpsRange(mode.fpsLower, mode.fpsUpper), frameRate = mode.fps
                            )
                            applyStabilization(builder, chars, current, stab)
                            val request = builder.build()
                            if (configured is CameraConstrainedHighSpeedCaptureSession) {
                                configured.setRepeatingBurst(
                                    configured.createHighSpeedRequestList(request),
                                    frameCallback(myToken), handler
                                )
                            } else {
                                configured.setRepeatingRequest(request, frameCallback(myToken), handler)
                            }
                            Unit
                        }
                        session = configured
                        output.start()
                        submit()
                        done = true
                        startingRecording = false
                        cancelPending = null
                        submitRecordRequest = {
                            try { submit() } catch (e: Exception) {
                                postStatus("RECORDING", "PENGATURAN DITOLAK: ${e.message}")
                            }
                        }
                        recorder = output
                        recording = true
                        val slow = if (mode.fpsLower < mode.fps) " (bisa turun saat gelap)" else ""
                        val fallback = if (mode.resolution != config.resolution || mode.fps != config.fps) {
                            " (pengganti ${config.resolution} ${config.fps})"
                        } else ""
                        val silent = if (audio.enabled && !output.audioActive) " • MIKROFON GAGAL, TANPA AUDIO" else ""
                        recordInfo = "${mode.resolution} ${mode.fps}$slow$fallback • $codec • ${stab.title}$silent"
                        mainHandler.post { onRecordingChanged(true, "") }
                        postStatus("RECORDING", recordInfo)
                        handler.postDelayed(statsTicker, 1000)
                    } catch (e: Exception) {
                        session = null
                        configured.close()
                        abort("VIDEO START FAILED: ${e.message ?: "UNKNOWN"}")
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    failed.close()
                    abort("KAMERA MENOLAK ${mode.resolution} ${mode.fps} FPS")
                }
            }
            createSession(
                device, current, listOf(previewTarget, cameraTarget), callback,
                if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED
                else SessionConfiguration.SESSION_REGULAR
            )
        } catch (e: Exception) {
            abort("VIDEO INIT FAILED: ${e.message ?: "UNKNOWN"}")
        }
    }

    /** Selesaikan rekaman yang sedang berjalan. File hanya dihapus kalau tidak bisa ditutup. */
    private fun finishRecording() {
        if (!recording) return
        recording = false
        handler.removeCallbacks(statsTicker)
        submitRecordRequest = null
        try { session?.stopRepeating() } catch (_: Exception) {}

        val gyro = stabilizer
        val gyroStats = gyro?.stats()
        gyro?.finish()
        gyro?.release()
        stabilizer = null

        val report = try { recorder?.stop(true) } catch (_: Exception) { null }
        recorder = null
        lastFrameAt = SystemClock.elapsedRealtime()

        var summary = report?.summary() ?: "Rekaman gagal disimpan"
        if (report != null && gyroStats != null) {
            summary += " • GYRO crop ${gyroStats.cropPercent}%, terpotong ${gyroStats.clippedPercent}%"
        }
        store.lastVideoReport = "$recordInfo\n$summary"
        val uri = report?.uri.orEmpty()
        mainHandler.post {
            onRecordingChanged(false, uri)
            onVideoReport(summary)
        }
        postStatus("LIVE", if (report != null) "VIDEO SAVED TO DCIM/NEXORA" else "VIDEO GAGAL DISIMPAN")
    }

    // ---------- Foto ----------

    private fun rotationFor(chars: CameraCharacteristics): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = chars.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
        val device = if (front) -deviceOrientation else deviceOrientation
        return (sensor + device + 360) % 360
    }

    private fun captureStill() {
        if (recording || captureInProgress) return
        val device = camera
        val active = session
        val surface = imageReader?.surface
        val current = lens
        if (device == null || active == null || surface == null || current == null || phase != Phase.LIVE) {
            return postStatus("WAITING", "CAMERA NOT READY")
        }
        val myToken = token
        try {
            captureInProgress = true
            postStatus("CAPTURING", "TAKING PHOTO")
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(surface)
                CameraControls.apply(this, characteristics(current), current, controls, video = false)
                set(CaptureRequest.JPEG_QUALITY, photoQuality.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, rotationFor(characteristics(current)))
            }.build()

            active.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (myToken != token) return
                    captureInProgress = false
                    captureFailures = 0
                    lastFrameAt = SystemClock.elapsedRealtime()
                    postStatus("LIVE", "PHOTO CAPTURED")
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    if (myToken == token) captureFailed(current)
                }
            }, handler)

            // Kalau HAL tidak pernah menjawab, jangan biarkan tombol macet.
            handler.postDelayed({
                if (myToken == token && captureInProgress) captureFailed(current)
            }, CAPTURE_TIMEOUT_MS)
        } catch (_: Exception) {
            captureFailed(current)
        }
    }

    private fun captureFailed(target: Lens) {
        captureInProgress = false
        lastFrameAt = SystemClock.elapsedRealtime()
        if (++captureFailures >= 2) {
            store.set(target.key, HealthState.LIMITED, "Preview jalan, pengambilan foto gagal")
            notifyHealth()
        }
        postStatus("LIVE", "PHOTO CAPTURE FAILED")
    }

    private fun saveJpeg(bytes: ByteArray) {
        var uri: Uri? = null
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val name = "NEXORA_$stamp.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Nexora")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val output = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            uri = output
            context.contentResolver.openOutputStream(output)?.use { it.write(bytes) }
                ?: throw IllegalStateException("Cannot open output stream")
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            context.contentResolver.update(output, done, null, null)
            mainHandler.post { if (!closed.get()) onPhotoSaved(output.toString()) }
            postStatus("LIVE", "SAVED: $name")
        } catch (_: Exception) {
            uri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            postStatus("LIVE", "FAILED TO SAVE PHOTO")
        }
    }

    // ---------- Surface ----------

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        post { startChain() }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        post {
            testing = false
            release()
            store.endAttempt()
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private companion object {
        const val OPEN_TIMEOUT_MS = 6000L
        const val FRAME_TIMEOUT_MS = 5000L
        const val STALL_TIMEOUT_MS = 4000L
        const val CAPTURE_TIMEOUT_MS = 8000L
        const val FRAMES_TO_CONFIRM = 3
    }
}
