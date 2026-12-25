package com.example.tvalici

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class VideoLimit(val width: Int, val height: Int, val fps: Int) {
    override fun toString() = "${width}×$height · $fps FPS"
}

internal class HardwareProfile(context: Context, refresh: Float, width: Int) {
    private val prefs = context.getSharedPreferences("device-profile", Context.MODE_PRIVATE)
    val device = "${Build.MANUFACTURER} ${Build.MODEL}"
    private val limits = listOf(VideoLimit(1920,1080,60), VideoLimit(1920,1080,30),
        VideoLimit(1280,720,60), VideoLimit(1280,720,30))
    private val supported = runCatching {
        val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first {
            !it.isEncoder && it.supportedTypes.contains(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        val cap = codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities!!
        limits.filter { cap.areSizeAndRateSupported(it.width, it.height, it.fps.toDouble()) }
    }.getOrDefault(emptyList()).ifEmpty { listOf(limits.last()) }
    val options = listOf("auto") + supported.map { "${it.height}p${it.fps}" }
    private val automatic = supported.firstOrNull {
        it.fps <= refresh + 1 && (width >= 1800 || it.width <= 1280)
    } ?: supported.last()
    @Volatile var mode = prefs.getString("mode", null)?.takeIf { it in options } ?: "auto"
        private set
    val limit get() = supported.getOrNull(options.indexOf(mode) - 1) ?: automatic
    fun select(value: String) {
        if (value in options) {
            mode = value
            prefs.edit().putString("mode", mode).apply()
        }
    }
}

internal fun validImage(file: File): Boolean {
    val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, opt)
    return opt.outWidth > 0 && opt.outHeight > 0
}

internal fun sampledImage(file: File): Bitmap? {
    val opt = BitmapFactory.Options().apply { inSampleSize = 1; inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, opt)
    if (opt.outWidth < 1 || opt.outHeight < 1) return null
    while (maxOf(opt.outWidth, opt.outHeight) / opt.inSampleSize > 1920) opt.inSampleSize *= 2
    opt.inJustDecodeBounds = false
    return BitmapFactory.decodeFile(file.path, opt)
}

/** Local summaries only. No media URLs, device addresses, PINs or request bodies. */
internal class SessionReports(context: Context) {
    private val prefs = context.getSharedPreferences("local-reports", Context.MODE_PRIVATE)
    private val rows = JSONArray(prefs.getString("rows", "[]") ?: "[]")
    private var start = 0L
    private var samples = 0
    private var fpsSum = 0L
    private var maxQueue = 0L
    private var summary = ""
    @Synchronized fun begin() {
        if (start != 0L) end("replaced")
        start = System.currentTimeMillis()
        samples = 0
        fpsSum = 0
        maxQueue = 0
        summary = ""
    }
    @Synchronized fun sample(fps: Int, w: Int, h: Int) {
        if (start == 0L || w <= 0 || h <= 0) return
        val stats = MirrorStats.current
        fpsSum += fps
        samples++
        maxQueue = maxOf(maxQueue, stats.queueMs)
        summary = "${w}×$h · ${fpsSum / samples} FPS · queue max $maxQueue ms · " +
            "drops ${stats.dropped} · skips ${stats.outputSkipped.get()} · buffer ${SyncSettings.effectiveJitterMs} ms"
    }
    @Synchronized fun end(reason: String) {
        if (start == 0L) return
        add("AirPlay", "$reason · ${((System.currentTimeMillis() - start) / 1000).coerceAtLeast(0)} s · $summary")
        start = 0
    }
    @Synchronized fun log(message: String) {
        val reason = when {
            message.startsWith("Connection closed:") && message.contains("mirror=true") -> "Control socket closed"
            message.startsWith("Mirroring error:") && !message.contains("EOFException") -> "Mirror socket interrupted"
            message.startsWith("Network lost:") -> "LAN lost"
            message.startsWith("Invalid packet size") -> "Invalid frame size"
            message.startsWith("Playback error:") -> message.take(90)
            message.startsWith("Decoder error") || message.startsWith("Decoder output error") -> "Decoder error"
            message.startsWith("DLNA discovery failed") -> "DLNA discovery failed"
            message.startsWith("Video backlog") -> "Video queue full"
            else -> return
        }
        add("Event", "$reason · $summary")
    }
    @Synchronized fun add(kind: String, data: String) {
        rows.put(JSONObject().put("time",System.currentTimeMillis()).put("kind",kind).put("data",data)
            .put("version",BuildConfig.VERSION_CODE))
        while (rows.length() > 60) rows.remove(0)
        prefs.edit().putString("rows", rows.toString()).apply()
    }
    @Synchronized fun clear() {
        while (rows.length() > 0) rows.remove(0)
        prefs.edit().remove("rows").apply()
    }
    @Synchronized fun json() = rows.toString()
}
