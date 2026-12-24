package com.example.tvalici

import java.net.Inet6Address
import java.net.Socket

/** Main-thread only. Network identity can change even when DHCP returns the same address. */
internal class LanChanges {
    private val live = mutableMapOf<String, Set<String>>()
    private var seen = false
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
