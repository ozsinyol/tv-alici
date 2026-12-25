package com.example.tvalici

import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

fun main() {
    val protocol = DlnaProtocol
    check(!protocol.validSource("http://127.0.0.1@192.0.2.10/video", "192.0.2.10"))
    check(!protocol.validSource("file:///tmp/video.mp4", "127.0.0.1"))
    check(!protocol.validSource("http://192.0.2.1/video", "192.0.2.2"))
    check(protocol.seconds("01:02:03.5") == 3723L)
    check(protocol.seconds("00:65:00") == null)
    val info = LinkedBlockingQueue<String>()
    val commands = LinkedBlockingQueue<Pair<String,String>>()
    val approved = java.util.concurrent.atomic.AtomicBoolean(false)
    val tv = DlnaRenderer("127.0.0.1", "TV & Test", "uuid:123", { approved.get() },
        { DlnaState("PLAYING", 65, 100, 22) }, { action, value -> commands.add(action to value) }, { info.add(it) })
    tv.open()
    try {
        val event = info.poll(5, TimeUnit.SECONDS)
        check(event?.startsWith("DLNA ready") == true) { event.orEmpty() }
        val base = "http://127.0.0.1:${tv.listeningPort}"
        java.net.DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1")).use { socket ->
            socket.soTimeout = 3500
            val query = ("M-SEARCH * HTTP/1.1\r\nMAN: \"ssdp:discover\"\r\nST: ${protocol.device}\r\n\r\n").toByteArray()
            socket.send(java.net.DatagramPacket(query, query.size, socket.localAddress, 1900))
            val packet = java.net.DatagramPacket(ByteArray(2048), 2048)
            socket.receive(packet)
            val response = String(packet.data, 0, packet.length)
            check("LOCATION: $base/device.xml" in response && "ST: ${protocol.device}" in response)
        }
        for (path in protocol.services.keys + "device") {
            URI("$base/$path.xml").toURL().openStream().use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        }
        fun action(name: String, args: String = "", ok: Boolean = true, service: String = "AVTransport"): String {
            val c = URI("$base/$service").toURL().openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.readTimeout = 2000
            val urn = protocol.urn(service)
            c.setRequestProperty("SOAPACTION", "\"$urn#$name\"")
            c.setRequestProperty("Content-Type", "text/xml")
            val body = protocol.envelope("<u:$name xmlns:u=\"$urn\"><InstanceID>0</InstanceID>$args</u:$name>")
            c.outputStream.use { it.write(body.toByteArray()) }
            check(c.responseCode == if (ok) 200 else 500) { "$name: ${c.responseCode}" }
            return (if (ok) c.inputStream else c.errorStream).bufferedReader().use { it.readText() }
        }
        action("Play", ok = false)
        action("SetMute", "<DesiredMute>1</DesiredMute>", false, "RenderingControl")
        val media = "<CurrentURI>http://127.0.0.1:8000/movie.mp4?a=1&amp;b=2</CurrentURI>"
        action("SetAVTransportURI", media, false)
        approved.set(true)
        action("SetAVTransportURI", media)
        action("Play")
        check(commands.take().second.endsWith("?a=1&b=2"))
        check("00:01:05" in action("GetPositionInfo"))
        action("Pause")
        action("Seek", "<Unit>REL_TIME</Unit><Target>00:01:12</Target>")
        action("SetVolume", "<DesiredVolume>50</DesiredVolume>", service = "RenderingControl")
        check("NETWORK" in action("GetDeviceCapabilities"))
        check("NORMAL" in action("GetTransportSettings"))
        action("SetMute", "<DesiredMute>1</DesiredMute>", service = "RenderingControl")
        action("SetMute", "<DesiredMute>9</DesiredMute>", false, "RenderingControl")
        action("Stop")
        check(commands.toList() == listOf("Pause" to "", "Seek" to "72", "SetVolume" to "50", "SetMute" to "1", "Stop" to ""))
        approved.set(false)
        action("Play", ok = false)
        action("SetMute", "<DesiredMute>1</DesiredMute>", false, "RenderingControl")
        check(commands.size == 5)
        println("DLNA discovery, HTTP, XML, authorization and playback controls passed")
    } finally { tv.shutdown() }
}
