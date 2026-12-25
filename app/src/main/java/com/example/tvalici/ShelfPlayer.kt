package com.example.tvalici

import android.net.Uri
import android.os.Handler
import android.view.View
import android.widget.ImageView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import java.util.concurrent.ExecutorService

/** All transitions run on the UI thread. A stale image load must not replace a newer session. */
internal class ShelfPlayer(
    private val player: Player, private val photo: ImageView, private val handler: Handler,
    private val io: ExecutorService, private val done: () -> Unit, private val error: (String) -> Unit
) {
    private var items: List<ShelfItem> = emptyList()
    private var index = 0
    private var ticket = 0L
    private var interval = 5000L
    private val advance = Runnable { step(1) }
    var paused = false
        private set
    val current get() = items.getOrNull(index)
    val active get() = current != null
    val remaining get() = items.drop(index + 1).map { it.title }

    fun begin(list: List<ShelfItem>, seconds: Int) {
        cancel()
        interval = seconds.coerceIn(1, 120) * 1000L
        items = list
        index = 0
        show()
    }

    fun cancel() {
        ticket++
        handler.removeCallbacks(advance)
        if (active) {
            items = emptyList()
            photo.visibility = View.GONE
            photo.setImageDrawable(null)
            player.stop()
        }
        paused = false
    }

    fun step(direction: Int) {
        if (!active) return
        if (index + direction >= items.size) {
            cancel()
            done()
        } else {
            index = (index + direction).coerceAtLeast(0)
            show()
        }
    }

    fun pauseOrResume() {
        if (current?.photo == true) {
            paused = !paused
            handler.removeCallbacks(advance)
            if (!paused) handler.postDelayed(advance, interval)
        } else if (player.playWhenReady) player.pause() else player.play()
    }

    fun failed() {
        if (!active) return
        error("Playback error: album item")
        handler.removeCallbacks(advance)
        handler.postDelayed(advance, 1200)
    }

    private fun show() {
        val item = current ?: return
        val token = ++ticket
        handler.removeCallbacks(advance)
        paused = false
        player.stop()
        photo.visibility = View.GONE
        if (!item.file.exists()) return failed()
        if (item.photo) {
            io.execute {
                val bitmap = runCatching { sampledImage(item.file) }.getOrNull()
                handler.post {
                    if (ticket != token) return@post
                    if (bitmap == null) return@post failed()
                    photo.setImageBitmap(bitmap)
                    photo.visibility = View.VISIBLE
                    if (!paused) handler.postDelayed(advance, interval)
                }
            }
        } else {
            val media = MediaItem.Builder().setUri(Uri.fromFile(item.file))
            item.sub?.takeIf { it.exists() }?.let {
                val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(it))
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
                media.setSubtitleConfigurations(listOf(sub))
            }
            player.setMediaItem(media.build())
            player.prepare()
            player.play()
        }
    }
}
