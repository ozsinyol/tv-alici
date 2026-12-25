package com.example.tvalici

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Decodes H.264 frames with MediaCodec and draws them straight onto the Surface. */
class MirrorDecoder(
    private val surfaceProvider: () -> Surface?,
    private val onSize: (Int, Int) -> Unit,
    private val log: (String) -> Unit
) {
    @Volatile
    private var codec: MediaCodec? = null
    private var currentSps: ByteArray? = null
    private var currentPps: ByteArray? = null
    internal val stats = MirrorStats.Session()
    @Synchronized
    internal fun beginStats() { if (!released) MirrorStats.current = stats }

    private val pool = MirrorPipeline.BufferPool()
    private val queue = MirrorPipeline.FrameQueue()
    internal fun acquireFrameBuffer(size: Int): ByteArray = pool.acquire(size)
    internal fun recycleFrameBuffer(data: ByteArray) = pool.recycle(data)

    private val startCode = byteArrayOf(0, 0, 0, 1)
    private val rotation = SyncSettings.rotation
    private var currentWidth = 0
    private var currentHeight = 0

    private data class Timing(val arrivedNs: Long, val submittedNs: Long)
    // Per-codec map: real source PTS is no longer a fixed-rate ring index.
    private var timings = LinkedHashMap<Long, Timing>()

    @Volatile
    private var released = false
    @Volatile
    private var generation = 0L

    // Written under the decoder lock. An IDR is required after losing references.
    private var waitKey = true
    @Volatile
    private var outputStarted = false

    init {
        thread(name = "mirror-sched", isDaemon = true) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
            while (!released) {
                val f = try {
                    queue.poll(100)
                } catch (e: InterruptedException) {
                    null
                } ?: continue
                try {
                    updateQueueStats()
                    while (!released && f.generation == generation) {
                        val remaining = f.baseNs() + SyncSettings.videoDelayMs * 1_000_000L - System.nanoTime()
                        if (remaining <= 0) break
                        java.util.concurrent.locks.LockSupport.parkNanos(minOf(remaining, 10_000_000L))
                    }
                    feedNow(f)
                } finally {
                    pool.recycle(f.data)
                }
            }
        }
    }

    private fun updateQueueStats() {
        stats.queueFrames = queue.size()
        stats.queueBytes = queue.bytes()
    }

    /** Invalidate queued AND scheduler-held frames without recycling the latter before use ends. */
    private fun discardBacklog() {
        generation++
        stats.dropped += queue.clear(pool).toLong()
        waitKey = true
        updateQueueStats()
    }

    /** Re-creates the decoder if SPS/PPS changed (or arrived for the first time). */
    @Synchronized
    fun configure(sps: ByteArray, pps: ByteArray, width: Int, height: Int) {
        if (released) return
        if (codec != null && currentWidth == width && currentHeight == height &&
            currentSps?.contentEquals(sps) == true &&
            currentPps?.contentEquals(pps) == true
        ) return

        discardBacklog()
        releaseCodec()
        val surface = surfaceProvider()
        if (surface == null || !surface.isValid) {
            log("Video surface is not ready")
            return
        }
        var candidate: MediaCodec? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(startCode + sps))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(startCode + pps))
            if (rotation != 0) format.setInteger(MediaFormat.KEY_ROTATION, rotation)
            format.setInteger("low-latency", 1) // ignored on older versions
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
            // Run the decoder at full speed (the real-time hint); it should not stay in a low-power/low-speed mode.
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            candidate = c
            applyVendorLowLatency(format, c.name)
            c.configure(format, surface, null, 0)
            c.start()
            codec = c
            currentSps = sps
            currentPps = pps
            currentWidth = width
            currentHeight = height
            timings = LinkedHashMap()
            waitKey = true
            outputStarted = false
            log("Decoder ready ${width}x$height")
            startDrain(c, timings)
        } catch (e: Exception) {
            log("Could not set up the decoder: ${e.javaClass.simpleName} ${e.message}")
            if (codec != null) releaseCodec() else try {
                candidate?.release()
            } catch (_: Exception) {}
        }
    }

    private fun startDrain(c: MediaCodec, submitted: LinkedHashMap<Long, Timing>) {
        thread(name = "mirror-drain", isDaemon = true) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val info = MediaCodec.BufferInfo()
            var pending = -1
            var pendingTiming: Timing? = null
            var queueSum = 0L
            var decodeSum = 0L
            var samples = 0
            var outCount = 0
            while (codec === c) {
                try {
                    val i = c.dequeueOutputBuffer(info, if (pending >= 0) 0L else 10_000L)
                    if (codec !== c) break
                    when {
                        i >= 0 -> {
                            if (pending >= 0) {
                                c.releaseOutputBuffer(pending, false)
                                stats.outputSkipped.incrementAndGet()
                            }
                            pending = i
                            if (codec === c) outputStarted = true
                            val t = synchronized(submitted) { submitted.remove(info.presentationTimeUs) }
                            pendingTiming = t
                            stats.decoded.incrementAndGet()
                            if (t != null) {
                                val queueNs = t.submittedNs - t.arrivedNs
                                val decodeNs = System.nanoTime() - t.submittedNs
                                stats.queueMs = queueNs / 1_000_000
                                stats.decodeMs = decodeNs / 1_000_000
                                queueSum += queueNs
                                decodeSum += decodeNs
                                samples++
                            }
                            outCount++
                            if (outCount % 300 == 0) {
                                val divisor = maxOf(1, samples).toLong() * 1_000_000L
                                log(
                                    "Video pipeline: arrival->codec avg ${queueSum / divisor} ms, " +
                                        "codec->output avg ${decodeSum / divisor} ms ($samples samples), " +
                                        "queue ${stats.queueFrames} frames / ${stats.queueBytes / 1024} KiB, " +
                                        "input drops ${stats.dropped}, output skips ${stats.outputSkipped.get()}"
                                )
                                queueSum = 0L; decodeSum = 0L; samples = 0
                            }
                        }
                        i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportSize(c.outputFormat)
                        i == MediaCodec.INFO_TRY_AGAIN_LATER -> if (pending >= 0) {
                            c.releaseOutputBuffer(pending, true) // preserve immediate/low-latency output policy
                            stats.surfaceSubmitted.incrementAndGet()
                            pendingTiming?.let { stats.surfaceMs = (System.nanoTime() - it.arrivedNs) / 1_000_000 }
                            pending = -1
                            pendingTiming = null
                        }
                    }
                } catch (e: Exception) {
                    if (codec === c) log("Decoder output error: ${e.javaClass.simpleName} ${e.message}")
                    break
                }
            }
        }
    }

    private fun reportSize(f: MediaFormat) {
        try {
            var w = f.getInteger(MediaFormat.KEY_WIDTH)
            var h = f.getInteger(MediaFormat.KEY_HEIGHT)
            if (f.containsKey("crop-left") && f.containsKey("crop-right") &&
                f.containsKey("crop-top") && f.containsKey("crop-bottom")
            ) {
                w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
            }
            if (w > 0 && h > 0) { if (rotation % 180 == 0) onSize(w, h) else onSize(h, w) }
        } catch (e: Exception) {
            log("Could not read the output size: ${e.message}")
        }
    }

    /**
     * Takes ownership of the pooled Annex-B data on every path. Never discard an
     * arbitrary delta frame and continue decoding its dependents: resume at an IDR.
     */
    @Synchronized
    internal fun feed(data: ByteArray, len: Int, idr: Boolean, targetNs: Long, arrivedNs: Long, ptsUs: Long) {
        var enqueued = false
        try {
            if (released || codec == null || (waitKey && !idr)) {
                stats.dropped++
                return
            }
            val cap = if (outputStarted) {
                MAX_BACKLOG + (SyncSettings.videoDelayMs + SyncSettings.effectiveJitterMs) / 8
            } else MirrorPipeline.MAX_QUEUE_FRAMES
            val behind = outputStarted && queue.size() >= 2 && queue.peek()?.let {
                System.nanoTime() - it.baseNs() - SyncSettings.videoDelayMs * 1_000_000L > 50_000_000L
            } == true
            if (idr && SyncSettings.videoDelayMs == 0 && behind) discardBacklog()
            enqueued = queue.offer(MirrorPipeline.Frame(data, len, arrivedNs, targetNs, ptsUs, generation), cap)
            if (!enqueued) {
                discardBacklog()
                log("Video backlog limit reached; resuming at next IDR")
                if (idr) {
                    enqueued = queue.offer(MirrorPipeline.Frame(data, len, arrivedNs, targetNs, ptsUs, generation), cap)
                }
            }
            if (enqueued) waitKey = false else stats.dropped++
            updateQueueStats()
        } finally {
            if (!enqueued) pool.recycle(data)
        }
    }

    private fun feedNow(f: MirrorPipeline.Frame) {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (true) {
            if (tryFeed(f)) return
            if (System.nanoTime() > deadline) {
                synchronized(this) {
                    stats.dropped++
                    if (!released && f.generation == generation) {
                        discardBacklog()
                        log("Decoder input timed out; waiting for an IDR")
                    }
                }
                return
            }
            // Let configuration, release and producers acquire the decoder lock.
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
        }
    }

    /** true: consumed or discarded; false: no input buffer yet, retry. */
    @Synchronized
    private fun tryFeed(f: MirrorPipeline.Frame): Boolean {
        val c = codec
        if (released || f.generation != generation || c == null) {
            stats.dropped++
            return true
        }
        try {
            val idx = c.dequeueInputBuffer(5_000)
            if (idx < 0) return false
            val buf = c.getInputBuffer(idx)
            if (buf == null || f.len > buf.capacity()) {
                log("Decoder input buffer unavailable or too small: ${f.len}")
                c.queueInputBuffer(idx, 0, 0, f.ptsUs, 0)
                stats.dropped++
                discardBacklog()
                return true
            }
            buf.clear()
            buf.put(f.data, 0, f.len)
            synchronized(timings) {
                timings[f.ptsUs] = Timing(f.arrivedNs, System.nanoTime())
                if (timings.size > 256) timings.remove(timings.keys.first())
            }
            c.queueInputBuffer(idx, 0, f.len, f.ptsUs, 0)
        } catch (e: Exception) {
            synchronized(timings) { timings.remove(f.ptsUs) }
            stats.dropped++
            discardBacklog()
            log("Decoder error: ${e.javaClass.simpleName} ${e.message}; waiting for an IDR")
        }
        return true
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        generation++
        stats.dropped += queue.close(pool).toLong()
        updateQueueStats()
        pool.close()
        releaseCodec()
        currentSps = null
        currentPps = null
    }

    private fun releaseCodec() {
        val c = codec ?: return
        codec = null
        try {
            c.stop()
        } catch (e: Exception) {
            // may have already stopped
        }
        try {
            c.release()
        } catch (e: Exception) {
            // unimportant
        }
    }

    /** Adds vendor-specific low-latency keys depending on the decoder's name (an unmatched brand is left alone). */
    private fun applyVendorLowLatency(format: MediaFormat, codecName: String) {
        val n = codecName.lowercase()
        when {
            n.contains("qcom") || n.contains("qti") ->
                format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            n.contains("exynos") ->
                format.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
            n.contains("amlogic") ->
                format.setInteger("vendor.low-latency.enable", 1)
            n.contains("hisi") -> {
                format.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1)
                format.setInteger("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1)
            }
        }
        log("Decoder: $codecName")
    }

    private companion object {
        /** If more frames than this pile up (~0.5 s at 60 fps), the queue is emptied. */
        const val MAX_BACKLOG = 30
    }
}
