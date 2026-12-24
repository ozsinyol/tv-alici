package com.example.tvalici

import java.net.Inet6Address
import java.net.Socket

/** Main-thread only. Network identity can change even when DHCP returns the same address. */
internal class LanChanges {
    private val live = mutableMapOf<String, Set<String>>()
    private var seen = false
    val ipv4: String? get() = live.values.asSequence().flatten().firstOrNull { ':' !in it && it != "0.0.0.0" }
    val connected get() = live.isNotEmpty()

    fun update(id: String, addresses: Set<String>): Boolean {
        if (addresses.isEmpty()) return live.remove(id) != null && connected
        val previous = live.put(id, addresses)
        val changed = seen && previous != addresses
        seen = true
        return changed
    }
}

internal fun Socket.enableAirPlayKeepAlive(channel: String, log: (String) -> Unit) {
    val family = if (inetAddress is Inet6Address) "IPv6" else "IPv4"
    try {
        keepAlive = true
        log("$channel $family TCP keepalive=$keepAlive")
    } catch (e: Exception) {
        log("$channel $family TCP keepalive unavailable: ${e.javaClass.simpleName}")
    }
}

/** Rotate only the listening socket. Accepted connections keep their original family. */
internal class AirPlayListener(
    private val port: Int,
    private val log: (String) -> Unit,
    private val accepted: (Socket, Boolean) -> Unit
) {
    private var listener: java.net.ServerSocket? = null
    private var target: String? = null
    @Volatile private var generation = 0L

    @Synchronized fun bind(ipv4Only: Boolean, ipv4: String?) {
        val address = if (ipv4Only) ipv4 else null
        val next = if (ipv4Only) address ?: "waiting" else "dual"
        if (next == target) return
        stop()
        target = next
        val token = generation
        if (ipv4Only && address == null) {
            log("AirPlay waiting for LAN IPv4")
            return
        }
        kotlin.concurrent.thread(name = "airplay-accept", isDaemon = true) {
            var failures = 0
            while (token == generation) {
                try {
                    java.net.ServerSocket().use { server ->
                        synchronized(this) {
                            if (token != generation) return@thread
                            listener = server
                        }
                        server.reuseAddress = true
                        val endpoint = if (address == null) java.net.InetSocketAddress(port)
                            else java.net.InetSocketAddress(address, port)
                        server.bind(endpoint)
                        log("AirPlay server :$port ($next)")
                        failures = 0
                        while (token == generation) {
                            val socket = server.accept()
                            if (token != generation) socket.close() else accepted(socket, ipv4Only)
                        }
                    }
                } catch (e: java.io.IOException) {
                    if (token != generation) return@thread
                    if (failures++ < 3) log("AirPlay listener $next: ${e.message}, retrying")
                    Thread.sleep(if (failures <= 3) 1000L else 5000L)
                }
            }
        }
    }

    @Synchronized fun stop() {
        generation++
        target = null
        runCatching { listener?.close() }
        listener = null
    }
}
