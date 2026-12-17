package com.ryuzee.nexora

/* Aturan pemilihan mode video. Tanpa API Android supaya bisa dites di JVM. */

enum class StabMode(val title: String) {
    AUTO("AUTO"),
    OFF("OFF"),
    OIS("OIS"),
    EIS("EIS kamera"),
    GYRO("GYRO EIS (eksperimental)")
}

data class NexoraVideoConfig(
    val resolution: String = "1080P",
    val fps: Int = 30,
    val bitrateMbps: Int = 16,
    val codec: String = "H264",
    val stabilization: StabMode = StabMode.AUTO,
    val cropPercent: Int = 10
)

data class NexoraAudioConfig(
    val enabled: Boolean = true,
    val channels: Int = 1,
    val sampleRate: Int = 48000,
    val bitrate: Int = 192000
)

data class FpsRange(val lower: Int, val upper: Int)

/** [maxFps] dari min frame duration kamera; 0 berarti kamera tidak melaporkannya. */
data class SizeSupport(val width: Int, val height: Int, val maxFps: Double)

data class HighSpeedSupport(val width: Int, val height: Int, val ranges: List<FpsRange>)

data class VideoMode(
    val resolution: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val highSpeed: Boolean,
    /** Kalau lebih kecil dari [fps], kamera boleh menurunkan FPS di tempat gelap. */
    val fpsLower: Int,
    /** Actual advertised AE/high-speed upper bound used in the capture request. */
    val fpsUpper: Int = fps
)

object VideoPlanner {
    val SIZES = listOf(
        "720P" to (1280 to 720),
        "1080P" to (1920 to 1080),
        "1440P" to (2560 to 1440),
        "4K" to (3840 to 2160)
    )
    val FPS = listOf(24, 25, 30, 48, 50, 60, 90, 120, 240)

    /**
     * Prefer a fixed-rate range. Some HALs only expose variable ranges such as
     * 30-60; those still support a 60 FPS target and must not disappear.
     */
    fun pickFpsRange(ranges: List<FpsRange>, fps: Int): FpsRange? =
        ranges.filter { it.lower <= fps && it.upper >= fps }
            .minWithOrNull(compareBy<FpsRange>(
                { if (it.lower == fps && it.upper == fps) 0 else 1 },
                { it.upper - it.lower },
                { -it.lower }
            ))

    /** Constrained high-speed sessions require one of the exact advertised ranges. */
    private fun pickHighSpeedRange(ranges: List<FpsRange>, fps: Int): FpsRange? =
        ranges.filter { it.upper == fps }.maxByOrNull { it.lower }

    /**
     * Semua kombinasi yang benar-benar didukung kamera DAN encoder.
     * Dengan exposure manual, FPS diatur lewat frame duration sehingga AE range
     * tidak diperlukan.
     */
    fun modes(
        sizes: List<SizeSupport>,
        aeRanges: List<FpsRange>,
        highSpeed: List<HighSpeedSupport>,
        manualExposure: Boolean,
        encoderOk: (Int, Int, Int) -> Boolean
    ): List<VideoMode> = SIZES.flatMap { (name, size) ->
        val (w, h) = size
        FPS.mapNotNull { fps ->
            if (!encoderOk(w, h, fps)) return@mapNotNull null
            val regular = sizes.firstOrNull { it.width == w && it.height == h }
            if (regular != null && (regular.maxFps == 0.0 || regular.maxFps + 0.5 >= fps)) {
                val range = if (manualExposure) FpsRange(fps, fps) else pickFpsRange(aeRanges, fps)
                if (range != null) return@mapNotNull VideoMode(name, w, h, fps, false, range.lower, range.upper)
            }
            // Sesi high speed tidak bisa dipakai bersama exposure manual.
            val fast = highSpeed.firstOrNull { it.width == w && it.height == h }
            val range = fast?.let { pickHighSpeedRange(it.ranges, fps) }
            if (range != null && !manualExposure) VideoMode(name, w, h, fps, true, range.lower, range.upper) else null
        }
    }

    /** Kombinasi terdekat: pertahankan resolusi dulu, lalu FPS tertinggi yang tidak melebihi. */
    fun choose(modes: List<VideoMode>, resolution: String, fps: Int): VideoMode? {
        val order = SIZES.map { it.first }
        val wanted = order.indexOf(resolution).coerceAtLeast(0)
        return modes.minWithOrNull(
            compareBy<VideoMode>(
                { val i = order.indexOf(it.resolution); if (i <= wanted) wanted - i else 10 + i },
                { if (it.fps <= fps) fps - it.fps else 1000 + it.fps }
            )
        )
    }

    /** AUTO memilih yang sudah matang; GYRO harus dipilih sendiri selama belum teruji. */
    fun resolveStab(
        requested: StabMode,
        hasOis: Boolean,
        hasEis: Boolean,
        gyroUsable: Boolean
    ): StabMode = when (requested) {
        StabMode.AUTO -> if (hasEis) StabMode.EIS else if (hasOis) StabMode.OIS else StabMode.OFF
        StabMode.OIS -> if (hasOis) StabMode.OIS else StabMode.OFF
        StabMode.EIS -> if (hasEis) StabMode.EIS else StabMode.OFF
        StabMode.GYRO -> if (gyroUsable) StabMode.GYRO else StabMode.OFF
        StabMode.OFF -> StabMode.OFF
    }
}

/** Statistik frame dari timestamp asli, bukan dari angka FPS yang diminta. */
class FrameStats(private val targetFps: Int) {
    var frames = 0
        private set
    var dropped = 0
        private set
    var maxGapMs = 0.0
        private set
    private var first = 0L
    private var last = 0L

    @Synchronized
    fun add(ptsUs: Long) {
        if (frames == 0) {
            first = ptsUs
        } else {
            val gap = ptsUs - last
            val expected = 1_000_000.0 / targetFps
            if (gap > expected * 1.5) dropped += (gap / expected + 0.5).toInt() - 1
            maxGapMs = maxOf(maxGapMs, gap / 1000.0)
        }
        last = ptsUs
        frames++
    }

    @get:Synchronized
    val durationSec get() = if (frames > 1) (last - first) / 1_000_000.0 else 0.0

    @get:Synchronized
    val actualFps get() = if (frames > 1 && last > first) (frames - 1) * 1_000_000.0 / (last - first) else 0.0
}
