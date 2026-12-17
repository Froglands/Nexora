package com.ryuzee.nexora

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.media.MediaRecorder
import android.media.MediaCodecList
import android.media.MediaFormat

data class VideoCapability(
    val modes: List<VideoMode> = emptyList(),
    val codecs: List<String> = listOf("H264"),
    val hasOis: Boolean = false,
    val hasEis: Boolean = false,
    /** null = Gyro EIS bisa dipakai; selain itu alasan kenapa tidak. */
    val gyroBlocker: String? = "Belum diperiksa",
    val controls: ControlSupport = ControlSupport()
) {
    val stabModes: List<StabMode>
        get() = buildList {
            add(StabMode.AUTO)
            add(StabMode.OFF)
            if (hasOis) add(StabMode.OIS)
            if (hasEis) add(StabMode.EIS)
            if (gyroBlocker == null) add(StabMode.GYRO)
        }
}

object VideoSupport {
    private val codecInfos by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }

    fun mime(codec: String) =
        if (codec == "H265") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

    /** Nama encoder yang menyatakan sanggup pada ukuran dan FPS ini. */
    fun encoderName(codec: String, width: Int, height: Int, fps: Int): String? {
        val mime = mime(codec)
        return codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } &&
                try {
                    info.getCapabilitiesForType(mime).videoCapabilities
                        .areSizeAndRateSupported(width, height, fps.toDouble())
                } catch (_: Exception) { false }
        }?.name
    }

    fun gyroscope(context: Context): Sensor? =
        (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
            .getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    fun query(context: Context, lens: Lens, codec: String, manualExposure: Boolean): VideoCapability {
        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            // Stream map dan constrained-high-speed selalu diambil dari logical/open ID.
            // Pada multi-camera, physical ID sering tidak mengiklankan high-speed map,
            // meskipun logical camera menyediakan 1080p60/120.
            val chars = manager.getCameraCharacteristics(lens.openId)
            val physicalChars = lens.physicalId?.let {
                try { manager.getCameraCharacteristics(it) } catch (_: Exception) { null }
            } ?: chars
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return VideoCapability(gyroBlocker = "Kamera tidak melaporkan ukuran stream")

            // Recorder sizes are more consistently advertised than MediaCodec
            // sizes on several vendor Camera2 implementations. Merge all valid outputs.
            val outputSizes = linkedMapOf<Pair<Int, Int>, Double>()
            listOf(MediaRecorder::class.java, MediaCodec::class.java, SurfaceTexture::class.java)
                .forEach { outputClass ->
                    map.getOutputSizes(outputClass).orEmpty().forEach { size ->
                        val duration = try {
                            map.getOutputMinFrameDuration(outputClass, size)
                        } catch (_: Exception) { 0L }
                        val maxFps = if (duration > 0L) 1_000_000_000.0 / duration else 0.0
                        val key = size.width to size.height
                        outputSizes[key] = maxOf(outputSizes[key] ?: 0.0, maxFps)
                    }
                }
            val sizes = outputSizes.map { (size, maxFps) ->
                SizeSupport(size.first, size.second, maxFps)
            }
            val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                .orEmpty().map { FpsRange(it.lower, it.upper) }

            val highSpeedCapable = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
            val highSpeed = if (highSpeedCapable && lens.physicalId == null) {
                map.highSpeedVideoSizes.map { size ->
                    HighSpeedSupport(
                        size.width, size.height,
                        map.getHighSpeedVideoFpsRangesFor(size).map { FpsRange(it.lower, it.upper) }
                    )
                }
            } else emptyList()

            val modes = VideoPlanner.modes(sizes, aeRanges, highSpeed, manualExposure) { w, h, fps ->
                encoderName(codec, w, h, fps) != null
            }
            val codecs = listOf("H264", "H265").filter { encoderName(it, 1280, 720, 30) != null }

            val gyroBlocker = when {
                gyroscope(context) == null -> "HP tidak punya gyroscope"
                lens.facing != LensFacing.BACK -> "Baru tersedia untuk kamera belakang"
                lens.raw.focalMm <= 0f || lens.raw.sensorWidthMm <= 0f ->
                    "Kamera tidak melaporkan panjang fokus/ukuran sensor"
                map.getOutputSizes(SurfaceTexture::class.java).isNullOrEmpty() ->
                    "Kamera tidak mendukung pipeline GPU"
                else -> null
            }

            VideoCapability(
                modes = modes,
                codecs = codecs.ifEmpty { listOf("H264") },
                hasOis = (physicalChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?: chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION))
                    ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
                hasEis = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true,
                gyroBlocker = gyroBlocker,
                controls = ControlSupport.read(physicalChars)
            )
        } catch (e: Exception) {
            VideoCapability(gyroBlocker = "Gagal membaca kemampuan: ${e.message}")
        }
    }
}
