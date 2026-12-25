package com.example.tvalici

import java.net.URI
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Small UPnP AV renderer profile. No callback subscriptions or media library. */
internal object DlnaProtocol {
    const val device = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val transport = "AVTransport"
    const val connection = "ConnectionManager"
    const val rendering = "RenderingControl"
    const val formats = "http-get:*:video/mp4:*,http-get:*:audio/mpeg:*,http-get:*:application/vnd.apple.mpegurl:*"
    fun urn(service: String) = "urn:schemas-upnp-org:service:$service:1"
    fun esc(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    // Input and output argument names, in wire order.
    val services = mapOf(
        transport to mapOf(
            "SetAVTransportURI" to ("InstanceID CurrentURI CurrentURIMetaData" to ""),
            "Play" to ("InstanceID Speed" to ""), "Pause" to ("InstanceID" to ""),
            "Stop" to ("InstanceID" to ""), "Seek" to ("InstanceID Unit Target" to ""),
            "GetTransportInfo" to ("InstanceID" to "CurrentTransportState CurrentTransportStatus CurrentSpeed"),
            "GetPositionInfo" to ("InstanceID" to "Track TrackDuration TrackMetaData TrackURI RelTime AbsTime RelCount AbsCount"),
            "GetMediaInfo" to ("InstanceID" to "NrTracks MediaDuration CurrentURI CurrentURIMetaData NextURI NextURIMetaData PlayMedium RecordMedium WriteStatus"),
            "GetDeviceCapabilities" to ("InstanceID" to "PlayMedia RecMedia RecQualityModes"),
            "GetTransportSettings" to ("InstanceID" to "PlayMode RecQualityMode"),
            "GetCurrentTransportActions" to ("InstanceID" to "Actions")
        ),
        connection to mapOf(
            "GetProtocolInfo" to ("" to "Source Sink"),
            "GetCurrentConnectionIDs" to ("" to "ConnectionIDs"),
            "GetCurrentConnectionInfo" to ("ConnectionID" to "RcsID AVTransportID ProtocolInfo PeerConnectionManager PeerConnectionID Direction Status")
        ),
        rendering to mapOf(
            "GetMute" to ("InstanceID Channel" to "CurrentMute"),
            "SetMute" to ("InstanceID Channel DesiredMute" to ""),
            "GetVolume" to ("InstanceID Channel" to "CurrentVolume"),
            "SetVolume" to ("InstanceID Channel DesiredVolume" to "")
        )
    )

    fun description(name: String, id: String): String {
        val list = services.keys.joinToString("") {
            "<service><serviceType>${urn(it)}</serviceType><serviceId>urn:upnp-org:serviceId:$it</serviceId>" +
                "<SCPDURL>/$it.xml</SCPDURL><controlURL>/$it</controlURL><eventSubURL/></service>"
        }
        return """<?xml version="1.0" encoding="utf-8"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
            <device><deviceType>$device</deviceType><friendlyName>${esc(name)}</friendlyName>
            <manufacturer>TV Alici</manufacturer><modelName>TV Alici</modelName><UDN>$id</UDN>
            <serviceList>$list</serviceList></device></root>""".trimIndent()
    }

    fun scpd(service: String): String {
        val vars = mutableSetOf<String>()
        fun args(names: String, direction: String) = names.split(' ').filter { it.isNotEmpty() }.joinToString("") {
            vars.add(it)
            "<argument><name>$it</name><direction>$direction</direction><relatedStateVariable>$it</relatedStateVariable></argument>"
        }
        val actions = services.getValue(service).entries.joinToString("") { (action, spec) ->
            "<action><name>$action</name><argumentList>${args(spec.first, "in")}${args(spec.second, "out")}</argumentList></action>"
        }
        val states = vars.joinToString("") {
            val type = when (it) {
                "Track", "NrTracks", "InstanceID" -> "ui4"
                "DesiredMute", "CurrentMute" -> "boolean"
                "DesiredVolume", "CurrentVolume" -> "ui2"
                "RelCount", "AbsCount", "ConnectionID", "PeerConnectionID", "RcsID", "AVTransportID" -> "i4"
                else -> "string"
            }
            "<stateVariable sendEvents=\"no\"><name>$it</name><dataType>$type</dataType></stateVariable>"
        }
        return """<scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>$actions</actionList><serviceStateTable>$states</serviceStateTable></scpd>"""
    }

    fun parse(body: ByteArray, service: String, action: String): Map<String, String> {
        require(services[service]?.containsKey(action) == true)
        val text = body.toString(Charsets.UTF_8)
        require('\u0000' !in text && !text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true))
        val parser = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()
        parser.setEntityResolver { _, _ -> throw IllegalArgumentException("External XML") }
        val doc = parser.parse(org.xml.sax.InputSource(java.io.StringReader(text.trimStart('\uFEFF'))))
        val nodes = doc.getElementsByTagNameNS(urn(service), action)
        require(nodes.length == 1)
        val args = mutableMapOf<String, String>()
        val parts = nodes.item(0).childNodes
        for (i in 0 until parts.length) {
            val part = parts.item(i)
            if (part.nodeType == org.w3c.dom.Node.ELEMENT_NODE) args[part.localName] = part.textContent.trim()
        }
        require((args["InstanceID"] ?: "0") == "0")
        return args
    }

    fun validSource(raw: String, peer: String): Boolean = runCatching {
        val uri = URI(raw)
        uri.scheme in listOf("http", "https") && uri.host == peer && uri.rawUserInfo == null &&
            uri.port != 0 && uri.port <= 65535 && raw.length <= 4096
    }.getOrDefault(false)

    fun seconds(raw: String): Long? {
        if (!Regex("[0-9]{1,3}:[0-5][0-9]:[0-5][0-9]([.][0-9]+)?").matches(raw)) return null
        val (h, m, s) = raw.substringBefore('.').split(':').map { it.toLong() }
        return h * 3600 + m * 60 + s
    }
    fun time(s: Long) = String.format(Locale.US, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)

    fun envelope(content: String) = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>$content</s:Body></s:Envelope>"""
}
