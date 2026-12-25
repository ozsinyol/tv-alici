package com.example.tvalici

/**
 * Audio/video offset setting (milliseconds). Positive: the picture is delayed (if the audio arrives LATE relative to the picture),
 * negative: the audio is delayed (if the audio arrives EARLY relative to the picture). While mirroring on the TV it is changed
 * in 20 ms steps with the RIGHT/LEFT keys and is saved.
 */
object SyncSettings {
    const val MAX_MS = 500
    const val STEP_MS = 20

    /**
     * Video buffer (smooths network jitter). jitterBufferMs: AUTO (-1) = automatic, 0 = off, >0 = manual (ms).
     * Manual adjustment is in 20 ms steps with UP/DOWN, and the OK key returns to automatic.
     */
    const val AUTO = -1
    const val MAX_JITTER_MS = 200
    const val AUTO_MIN_MS = 40
    const val AUTO_MAX_MS = 160
    const val AUTO_START_MS = 80

    @Volatile
    var offsetMs = 0

    /** The configured buffer: AUTO, 0 (off) or manual ms. */
    @Volatile
    var jitterBufferMs = AUTO

    /** In automatic mode, the current buffer the receiver sets according to the jitter it measures (ms). */
    @Volatile
    var autoJitterMs = AUTO_START_MS

    /** The buffer actually applied (ms). */
    val effectiveJitterMs: Int get() = if (jitterBufferMs < 0) autoJitterMs else jitterBufferMs

    /** True while mirroring is live. Because the buffer delays the picture, the audio is delayed by the same amount (so sync is not broken). */
    @Volatile
    var mirrorLive = false

    val activeJitterMs: Int get() = if (mirrorLive) effectiveJitterMs else 0

    @Volatile var autoSync = false
    @Volatile var correctionMs = 0
    @Volatile var audioPathMs = -1L
    @Volatile var audioAtNs = 0L
    @Volatile var rotation = 0
    private val adjusted: Int get() = (offsetMs + if (autoSync && mirrorLive) correctionMs else 0).coerceIn(-MAX_MS, MAX_MS)
    val videoDelayMs: Int get() = maxOf(adjusted, 0)
    val audioDelayMs: Int get() = maxOf(-adjusted, 0) + activeJitterMs
}

/** Per-connection counters: late callbacks from an old decoder cannot affect a new session. */
object MirrorStats {
    class Session {
        @Volatile var frames = 0L
        @Volatile var dropped = 0L
        val decoded = java.util.concurrent.atomic.AtomicLong()
        val outputSkipped = java.util.concurrent.atomic.AtomicLong()
        val surfaceSubmitted = java.util.concurrent.atomic.AtomicLong()
        @Volatile var queueFrames = 0
        @Volatile var queueBytes = 0
        @Volatile var queueMs = -1L
        @Volatile var decodeMs = -1L
        @Volatile var surfaceMs = -1L
    }

    @Volatile var current = Session()
}

/** A shortcut for the configured buffer. Automatic tuning never changes the selected preset. */
internal enum class MirrorPreset(val bufferMs: Int) {
    GAME(0), BALANCED(SyncSettings.AUTO), CINEMA(120);

    companion object {
        fun current(): MirrorPreset? = values().firstOrNull { it.bufferMs == SyncSettings.jitterBufferMs }

        fun step(forward: Boolean): MirrorPreset {
            val selected = current() ?: return BALANCED
            val options = values()
            val index = selected.ordinal + if (forward) 1 else -1
            return options[(index + options.size) % options.size]
        }
    }
}

/** In automatic mode react early to sustained lateness, then wait a full
 * window before changing the audio and video delay again. */
internal class AdaptiveBuffer {
    private val samples = LongArray(150)
    private var count = 0
    private var late = 0
    private var lowWindows = 0
    private var earlyAllowed = true

    fun sample(jitterNs: Long, current: Int, automatic: Boolean): Int {
        if (!automatic) {
            count = 0
            late = 0
            lowWindows = 0
            earlyAllowed = true
            return current
        }
        samples[count++] = jitterNs
        if (jitterNs > current * 1_000_000L) late++
        val full = count == samples.size
        if (!full && !(earlyAllowed && count == 60 && late >= 6)) return current
        val sorted = samples.copyOf(count).apply { sort() }
        val p98 = sorted[count * 98 / 100] / 1_000_000L
        val desired = (((p98 + 29) / 20) * 20).toInt()
            .coerceIn(SyncSettings.AUTO_MIN_MS, SyncSettings.AUTO_MAX_MS)
        count = 0
        late = 0
        earlyAllowed = full
        lowWindows = if (full && desired < current) lowWindows + 1 else 0
        if (desired > current) return minOf(desired, current + 40)
        if (lowWindows >= 3) {
            lowWindows = 0
            return current - 20
        }
        return current
    }
}

/** Slow, bounded correction for differences between local audio and video pipeline delays.
 * Source capture and downstream display/audio hardware delays are not observable here. */
internal class DelayTracker {
    private val samples = IntArray(5)
    private var index = 0
    fun reset() { index = 0 }
    fun sample(audioMs: Long, videoMs: Long, manual: Int, correction: Int): Int {
        if (audioMs !in 0..750 || videoMs !in 0..750) {
            reset()
            return correction
        }
        samples[index++] = (audioMs - videoMs).toInt() + manual
        if (index < samples.size) return correction
        reset()
        val median = samples.sorted()[2]
        if (kotlin.math.abs(median) < 15) return correction
        return (correction + median.coerceIn(-10, 10)).coerceIn(-60, 60)
    }
}
