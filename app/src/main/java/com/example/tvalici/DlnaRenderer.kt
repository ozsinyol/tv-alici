package com.example.tvalici

import fi.iki.elonen.NanoHTTPD
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlin.concurrent.thread

internal data class DlnaState(val state: String = "STOPPED", val position: Long = 0,
    val duration: Long = 0, val volume: Int = 0, val muted: Boolean = false)

/** Opt-in, IPv4, same-subnet push playback. The sender must serve its own media. */
internal class DlnaRenderer(
    private val address: String, private val name: String, private val id: String,
    private val approve: (String) -> Boolean,
    private val state: () -> DlnaState,
    private val command: (String, String) -> Unit,
    private val log: (String) -> Unit
) : NanoHTTPD(address, 0) {
    private val protocol = DlnaProtocol
    private val local = InetAddress.getByName(address)
    private val iface = requireNotNull(NetworkInterface.getByInetAddress(local))
    private val bits = iface.interfaceAddresses.first { it.address == local }.networkPrefixLength.toInt()
    private val group = InetSocketAddress("239.255.255.250", 1900)
    private val targets = listOf("upnp:rootdevice", id, protocol.device) + protocol.services.keys.map(protocol::urn)
    private val lifecycle = Any()
    @Volatile private var alive = true
    @Volatile private var udp: MulticastSocket? = null
    @Volatile private var owner = ""
    @Volatile private var media = ""

    private fun nearby(peer: InetAddress): Boolean {
        if (bits !in 1..32 || peer.address.size != 4 || peer.isMulticastAddress || peer.isAnyLocalAddress) return false
        val mask = -1 shl (32 - bits)
        return (java.nio.ByteBuffer.wrap(local.address).int and mask) ==
            (java.nio.ByteBuffer.wrap(peer.address).int and mask)
    }

    fun open() {
        thread(name = "dlna-discovery", isDaemon = true) {
            try {
                synchronized(lifecycle) {
                    if (!alive) return@thread
                    start(6000, true)
                }
                MulticastSocket(null).use { socket ->
                    udp = socket
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(1900))
                    socket.networkInterface = iface
                    socket.timeToLive = 2
                    socket.soTimeout = 1500
                    socket.joinGroup(group, iface)
                    log("DLNA ready on $address:$listeningPort")
                    var refresh = 0L
                    val buf = ByteArray(2048)
                    while (alive) {
                        val now = System.nanoTime()
                        if (now >= refresh) {
                            for (target in targets) send(socket, group, target, true)
                            refresh = now + 90_000_000_000L
                        }
                        val packet = DatagramPacket(buf, buf.size)
                        try { socket.receive(packet) } catch (_: java.net.SocketTimeoutException) { continue }
                        if (!nearby(packet.address) || packet.port < 1024) continue
                        val request = String(buf, 0, packet.length, Charsets.US_ASCII)
                        if (!request.startsWith("M-SEARCH * HTTP/1.1") || !request.contains("ssdp:discover", true)) continue
                        val st = request.lineSequence().firstOrNull { it.startsWith("ST:", true) }
                            ?.substringAfter(':')?.trim() ?: continue
                        for (target in targets) if (st == "ssdp:all" || st == target) {
                            send(socket, InetSocketAddress(packet.address, packet.port), target, false)
                        }
                    }
                }
            } catch (e: Exception) {
                if (alive) log("DLNA discovery failed: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                alive = false
                synchronized(lifecycle) { stop() }
            }
        }
    }

    private fun send(socket: MulticastSocket, to: InetSocketAddress, target: String, announce: Boolean) {
        val usn = if (target == id) id else "$id::$target"
        val header = if (announce) "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: $target\r\nNTS: ssdp:alive"
            else "HTTP/1.1 200 OK\r\nEXT:\r\nST: $target"
        val data = ("$header\r\nUSN: $usn\r\nCACHE-CONTROL: max-age=180\r\n" +
            "LOCATION: http://$address:$listeningPort/device.xml\r\nSERVER: Android/1.0 UPnP/1.0 TVAlici/1.0\r\n\r\n").toByteArray()
        socket.send(DatagramPacket(data, data.size, to))
    }

    fun shutdown() {
        alive = false
        udp?.close()
    }

    private fun xml(content: String, status: Response.Status = Response.Status.OK) =
        newFixedLengthResponse(status, "text/xml; charset=utf-8", content)
    private fun fault(code: Int = 402) = xml(protocol.envelope(
        """<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>$code</errorCode><errorDescription>Request rejected</errorDescription></UPnPError></detail></s:Fault>"""
    ), Response.Status.INTERNAL_ERROR)

    override fun serve(session: IHTTPSession): Response {
        val peer = session.remoteIpAddress ?: return fault()
        if (!alive || !nearby(InetAddress.getByName(peer)) || session.headers.containsKey("origin")) return fault(606)
        val path = session.uri.removePrefix("/")
        if (session.method == Method.GET) {
            if (path == "device.xml") return xml(protocol.description(name, id))
            val service = path.removeSuffix(".xml")
            if (service in protocol.services) return xml(protocol.scpd(service))
        }
        if (session.method != Method.POST || path !in protocol.services) return xml("", Response.Status.NOT_FOUND)
        val soap = session.headers["soapaction"]?.trim()?.trim('"') ?: return fault(401)
        val action = soap.substringAfter('#')
        if (soap.substringBefore('#') != protocol.urn(path) || action !in protocol.services.getValue(path)) return fault(401)
        val size = session.headers["content-length"]?.toIntOrNull() ?: return fault()
        if (size !in 1..65536) return fault()
        return try {
            val data = ByteArray(size)
            DataInputStream(session.inputStream).readFully(data)
            val args = protocol.parse(data, path, action)
            if (action == "SetAVTransportURI") {
                val uri = args["CurrentURI"] ?: return fault()
                if (!protocol.validSource(uri, peer) || !approve(peer) || !alive) return fault(606)
            }
            if (action in listOf("Play", "Pause", "Stop", "Seek", "SetVolume", "SetMute") &&
                (owner != peer || !approve(peer))) return fault(606)
            synchronized(this) {
                if (!alive) return fault(606)
                if (action == "SetAVTransportURI") {
                    if (media.isNotEmpty() && (owner != peer || media != args["CurrentURI"])) command("Stop", "")
                    owner = peer
                    media = args.getValue("CurrentURI")
                    log("DLNA media accepted")
                }
                val owned = owner == peer
                val uri = if (owned) media else ""
                val current = if (owned) state() else DlnaState()
                val pos = protocol.time(current.position)
                val dur = protocol.time(current.duration)
                val values = when (action) {
                    "GetProtocolInfo" -> listOf("", protocol.formats)
                    "GetCurrentConnectionIDs" -> listOf("0")
                    "GetCurrentConnectionInfo" -> listOf("0","0","http-get:*:*:*","","-1","Input","OK")
                    "GetTransportInfo" -> listOf(if (uri.isEmpty()) "NO_MEDIA_PRESENT" else current.state, "OK","1")
                    "GetMediaInfo" -> listOf(if (uri.isEmpty()) "0" else "1",dur,uri,"","","","NETWORK","NOT_IMPLEMENTED","NOT_IMPLEMENTED")
                    "GetPositionInfo" -> listOf("1",dur,"",uri,pos,pos,"-1","-1")
                    "GetCurrentTransportActions" -> listOf("Play,Pause,Stop,Seek")
                    "GetDeviceCapabilities" -> listOf("NETWORK", "NOT_IMPLEMENTED", "NOT_IMPLEMENTED")
                    "GetTransportSettings" -> listOf("NORMAL", "NOT_IMPLEMENTED")
                    "GetMute" -> listOf(if (current.muted) "1" else "0")
                    "GetVolume" -> listOf(current.volume.toString())
                    "SetAVTransportURI" -> emptyList()
                    else -> {
                        if (!owned || uri.isEmpty()) return fault(606)
                        val value = when (action) {
                            "Play" -> uri
                            "Stop", "Pause" -> ""
                            "Seek" -> {
                                if (args["Unit"] !in listOf("REL_TIME","ABS_TIME")) return fault(710)
                                protocol.seconds(args["Target"].orEmpty())?.toString() ?: return fault(711)
                            }
                            "SetMute" -> when (args["DesiredMute"]?.lowercase()) {
                                "true", "1" -> "1"
                                "false", "0" -> "0"
                                else -> return fault()
                            }
                            "SetVolume" -> args["DesiredVolume"]?.toIntOrNull()?.takeIf { it in 0..100 }?.toString() ?: return fault()
                            else -> return fault(401)
                        }
                        command(action, value)
                        emptyList()
                    }
                }
                val fields = protocol.services.getValue(path).getValue(action).second.split(' ')
                val body = fields.zip(values).joinToString("") { (key, value) -> "<$key>${protocol.esc(value)}</$key>" }
                xml(protocol.envelope("""<u:${action}Response xmlns:u="${protocol.urn(path)}">$body</u:${action}Response>"""))
            }
        } catch (_: Exception) { fault() }
    }
}
