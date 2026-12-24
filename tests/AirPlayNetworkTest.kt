package com.example.tvalici

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

fun main() {
    val lan = LanChanges()
    val same = setOf("192.0.2.1", "fe80::1")
    check(!lan.update("211", same))
    check(!lan.update("211", same.reversed().toSet()))
    check(lan.update("212", same))
    check(lan.update("211", emptySet()))
    check(lan.connected)
    check(!lan.update("212", emptySet()))
    check(!lan.connected)
    check(lan.update("213", same))
    check(lan.update("213", setOf("192.0.2.2")))
    check(!lan.update("211", emptySet()))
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
