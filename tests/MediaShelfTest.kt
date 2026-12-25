package com.example.tvalici

fun main() {
    val dir = kotlin.io.path.createTempDirectory().toFile()
    try {
        val shelf = MediaShelf(dir) { it.length() == 4L }
        val album = "A & B 🏠"
        fun add(kind: String, id: String = "", data: String = "test", length: Long = data.length.toLong()) =
            shelf.upload(album, "../../video", kind, id, data.byteInputStream(), length)
        add("video")
        add("photo")
        check(runCatching { add("photo", data = "invalid") }.isFailure)
        val (video, photo) = shelf.playlist(album)
        check(video.file.parentFile == dir)
        check(runCatching { add("video", length = 12) }.isFailure)
        check(runCatching { add("srt", photo.id, "-->") }.isFailure)
        check(runCatching { add("srt", video.id) }.isFailure)
        add("srt", video.id, "1\n00:00:01,000 --> 00:00:03,000\nHello")
        shelf.edit(album, video.id, "down")
        val saved = MediaShelf(dir)
        check(saved.playlist(album).first().photo)
        val sub = checkNotNull(saved.playlist(album).last().sub)
        check("Hello" in sub.readText())
        saved.edit(album,video.id,"unsub")
        check(!sub.exists())
        saved.edit(album,video.id,"delete")
        saved.edit(album,photo.id,"delete")
        check(saved.json() == "{}" && dir.listFiles()!!.size == 1)
        val tracker = DelayTracker()
        var value = 0
        repeat(100) { value = tracker.sample(100, 0, 0, value) }
        check(value == 60)
        repeat(100) { value = tracker.sample(0, 100, 0, value) }
        check(value == -60)
        repeat(10) { check(tracker.sample(1000, 1, 0, value) == value) }
        println("Album persistence, SRT, cleanup and A/V limits passed")
    } finally { dir.deleteRecursively() }
}
