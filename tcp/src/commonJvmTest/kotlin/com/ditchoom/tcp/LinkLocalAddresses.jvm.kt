package com.ditchoom.tcp

import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/**
 * Those on which two bare JDK channels of this machine reach each other. macOS lets a listener bind on a VPN's interface (`utun`) and on
 * `awdl0`, and a connect to it from the same machine is never answered: that is the system's, and says nothing about this library.
 */
internal actual fun linkLocalAddressesWithZones(): List<String> {
    val all =
        NetworkInterface
            .getNetworkInterfaces()
            ?.toList()
            .orEmpty()
            .filter { it.isUp }
            .flatMap { nic ->
                nic.inetAddresses
                    .toList()
                    .filterIsInstance<Inet6Address>()
                    .filter { it.isLinkLocalAddress }
                    .map { it.hostAddress.substringBefore('%') + "%" + nic.name to it }
            }
    val answering = answeringBareChannels(all)
    val silent = all.map { it.first } - answering
    if (silent.isNotEmpty()) println("NOT USED, no answer yet between two bare JDK channels there: $silent")
    return answering.toList()
}

/**
 * Dials every address at once and stops at the second that answers: only a machine with fewer waits for the silent ones. Kept by the text
 * with its zone: [Inet6Address.equals] leaves the zone out, and macOS gives `awdl0` and `llw0` the same address.
 */
private fun answeringBareChannels(addresses: List<Pair<String, Inet6Address>>): Set<String> {
    val answering = LinkedHashSet<String>()
    val opened = mutableListOf<AutoCloseable>()
    Selector.open().use { selector ->
        try {
            for ((text, address) in addresses) {
                try {
                    val server = ServerSocketChannel.open().also(opened::add)
                    server.socket().bind(InetSocketAddress(address, 0))
                    val client = SocketChannel.open().also(opened::add)
                    client.configureBlocking(false)
                    if (client.connect(InetSocketAddress(address, server.socket().localPort))) {
                        answering += text
                    } else {
                        client.register(selector, SelectionKey.OP_CONNECT, text)
                    }
                } catch (e: IOException) {
                    println("NOT USED, a bare JDK channel is refused on $text: $e")
                }
            }
            while (answering.size < 2 && selector.keys().any { it.isValid }) {
                if (selector.select(BARE_ANSWER_MS) == 0) break
                for (key in selector.selectedKeys()) {
                    val connected =
                        try {
                            (key.channel() as SocketChannel).finishConnect()
                        } catch (e: IOException) {
                            println("NOT USED, a bare JDK connect failed on ${key.attachment()}: $e")
                            false
                        }
                    if (connected) answering += key.attachment() as String
                    key.cancel()
                }
                selector.selectedKeys().clear()
            }
        } finally {
            opened.forEach { it.close() }
        }
    }
    return answering
}

private const val BARE_ANSWER_MS = 2_000L

internal actual fun interfaceIndex(name: String): Int = NetworkInterface.getByName(name).index
