package com.example.tvalici

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class ShelfItem(val id: String, val title: String, val photo: Boolean, val file: File, val sub: File?)

/** User-saved media is separate from the disposable streaming queue. */
internal class MediaShelf(private val dir: File, private val validPhoto: (File) -> Boolean = { true }) {
    private val catalog = File(dir, "index.json")
    private val busy = AtomicBoolean()
    private var index: JSONObject

    init {
        check(dir.isDirectory || dir.mkdirs())
        index = if (catalog.exists()) JSONObject(catalog.readText()) else JSONObject()
        dir.listFiles()?.filter { it.extension == "part" }?.forEach { it.delete() }
    }

    private fun list(doc: JSONObject, name: String): JSONArray =
        doc.optJSONArray(name) ?: throw IllegalArgumentException("Unknown album")

    private fun find(arr: JSONArray, id: String): Int =
        (0 until arr.length()).firstOrNull { arr.getJSONObject(it).getString("id") == id }
            ?: throw IllegalArgumentException("Unknown item")

    private fun save(next: JSONObject) {
        val temp = File(dir, "index.part")
        temp.writeText(next.toString())
        check(temp.renameTo(catalog))
        index = next
    }

    @Synchronized fun json() = index.toString()

    @Synchronized fun playlist(name: String): List<ShelfItem> {
        val arr = list(index, name)
        return (0 until arr.length()).map {
            val obj = arr.getJSONObject(it)
            val id = obj.getString("id")
            ShelfItem(id, obj.getString("name"), obj.getBoolean("photo"), File(dir, id),
                obj.optString("sub").takeIf { key -> key.isNotBlank() }?.let { key -> File(dir, key) })
        }
    }

    @Synchronized fun edit(name: String, id: String, op: String) {
        val next = JSONObject(index.toString())
        val arr = list(next, name)
        val pos = find(arr, id)
        val obj = arr.getJSONObject(pos)
        val garbage = mutableListOf<File>()
        when (op) {
            "delete", "unsub" -> {
                if (op == "delete") {
                    arr.remove(pos)
                    garbage.add(File(dir, id))
                    if (arr.length() == 0) next.remove(name)
                }
                if (obj.has("sub")) garbage.add(File(dir, obj.remove("sub").toString()))
            }
            "up", "down" -> {
                val to = pos + if (op == "up") -1 else 1
                require(to in 0 until arr.length())
                arr.put(pos, arr.getJSONObject(to))
                arr.put(to, obj)
            }
            else -> throw IllegalArgumentException("Unknown action")
        }
        save(next)
        garbage.forEach { it.delete() }
    }

    fun upload(name: String, title: String, kind: String, target: String, input: InputStream, length: Long) {
        require(name.isNotBlank() && name.length <= 48 && name.none { it.isISOControl() })
        require(title.isNotBlank() && title.length <= 240 && title.none { it.isISOControl() })
        val limit = when (kind) {
            "srt" -> 2L shl 20
            "photo" -> 32L shl 20
            "video" -> 2L shl 30
            else -> throw IllegalArgumentException("Bad type")
        }
        require(length in 1..limit && dir.usableSpace > length + (128L shl 20))
        check(busy.compareAndSet(false, true))
        val id = UUID.randomUUID().toString()
        val temp = File(dir, "$id.part")
        val file = File(dir, id)
        try {
            temp.outputStream().use { out ->
                val buf = ByteArray(65536)
                var left = length
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    require(n > 0)
                    out.write(buf, 0, n)
                    left -= n
                }
            }
            if (kind == "photo") require(validPhoto(temp))
            if (kind == "srt") require("-->" in temp.readText())
            synchronized(this) {
                val next = JSONObject(index.toString())
                val arr = next.optJSONArray(name) ?: JSONArray().also {
                    require(next.length() < 40)
                    next.put(name, it)
                }
                var old: String? = null
                if (kind == "srt") {
                    val video = arr.getJSONObject(find(arr, target))
                    require(!video.getBoolean("photo"))
                    old = video.optString("sub")
                    video.put("sub", id)
                } else {
                    require(arr.length() < 200)
                    arr.put(JSONObject().put("id", id).put("name", title).put("photo", kind == "photo").put("bytes", length))
                }
                check(temp.renameTo(file))
                try { save(next) } catch (e: Exception) { file.delete(); throw e }
                if (!old.isNullOrEmpty()) File(dir, old).delete()
            }
        } finally {
            temp.delete()
            busy.set(false)
        }
    }
}
