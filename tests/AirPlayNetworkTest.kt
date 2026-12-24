package com.example.tvalici

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

fun main() {
    listenerTest()
    val lan = LanChanges()
    val same = setOf("192.0.2.1", "fe80::1")
    check(!lan.update("211", same))
    check(!lan.update("211", same.reversed().toSet()))
    check(lan.update("212", same))
    check(lan.update("211", emptySet()))
    check(lan.connected && lan.ipv4 == "192.0.2.1")
    check(!lan.update("212", emptySet()))
    check(!lan.connected && lan.ipv4 == null)
    check(lan.update("213", same))
    check(lan.update("213", setOf("192.0.2.2")))
    check(!lan.update("211", emptySet()))
    check(lan.ipv4 == "192.0.2.2")
    check(lan.update("213", setOf("fe80::1")))
    check(lan.connected && lan.ipv4 == null)
    for (host in listOf("127.0.0.1", "::1")) {
        val address = InetAddress.getByName(host)
        ServerSocket(0, 1, address).use { server ->
            Socket(address, server.localPort).use { sender ->
                server.accept().use { receiver ->
                    receiver.enableAirPlayKeepAlive("Test", ::println)
                    check(receiver.keepAlive)
                    sender.getOutputStream().write(42)
                    check(receiver.getInputStream().read() == 42)
                }
            }
        }
    }
    println("LAN change and TCP checks passed")
}

private fun listenerTest() {
    val port = ServerSocket(0).use { it.localPort }
    val ready = java.util.concurrent.LinkedBlockingQueue<String>()
    val clients = java.util.concurrent.LinkedBlockingQueue<Pair<Socket, Boolean>>()
    val listener = AirPlayListener(port, { ready.add(it) }) { socket, restricted ->
        clients.add(socket to restricted)
    }
    fun bind(restricted: Boolean) {
        listener.bind(restricted, "127.0.0.1")
        check(ready.poll(3, java.util.concurrent.TimeUnit.SECONDS)?.startsWith("AirPlay server") == true)
    }
    try {
        bind(false)
        Socket("::1", port).use { existing ->
            val (peer, restricted) = clients.take()
            check(!restricted)
            peer.use {
                bind(true)
                existing.getOutputStream().write(73)
                peer.soTimeout = 1500
                check(peer.getInputStream().read() == 73)
                try {
                    Socket("::1", port).use { error("IPv6 accepted in IPv4 mode") }
                } catch (_: java.net.ConnectException) {}
                Socket("127.0.0.1", port).use {
                    val (ipv4, only) = clients.take()
                    ipv4.close()
                    check(only)
                }
                listener.bind(true, null)
                check(ready.take().contains("waiting"))
                bind(false)
                for (host in listOf("127.0.0.1", "::1")) {
                    Socket(host, port).use {
                        val (restored, only) = clients.take()
                        restored.close()
                        check(!only)
                    }
                }
            }
        }
    } finally {
        listener.stop()
    }
}
