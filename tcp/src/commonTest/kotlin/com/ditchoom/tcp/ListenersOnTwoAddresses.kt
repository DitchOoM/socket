package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PORT_DRAWS = 5

/** Whether this machine has an IPv6 loopback to listen on. */
internal suspend fun ipv6Loopback(): Boolean {
    val server = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
    return try {
        server.bind(BindTo.loopback(LocalPort.Ephemeral, IpFamily.V6))
        true
    } catch (e: Throwable) {
        println("no IPv6 loopback listener: $e")
        false
    } finally {
        server.close()
    }
}

/**
 * Two listeners share a port when each names an address of its own (both loopbacks, and a loopback with another address of this machine), as
 * the JVM, Node and Linux have it. Network.framework on macOS refuses a listener on ::1 beside one on 127.0.0.1.
 */
internal suspend fun assertListenersOnTwoAddressesShareAPort() {
    val v4 = IpAddress("127.0.0.1")
    if (ipv6Loopback()) sharesAPort(v4, IpAddress("::1"))
    lanAddress()?.let { sharesAPort(v4, IpAddress(it)) }
}

/** In either order. Another process may hold the first's port on the second address: then another port is drawn. */
private suspend fun sharesAPort(
    one: IpAddress,
    other: IpAddress,
) {
    for ((first, second) in listOf(one to other, other to one)) {
        val refusals = mutableListOf<Throwable>()
        while (refusals.size < PORT_DRAWS) refusals += bothListen(first, second) ?: break
        assertTrue(refusals.size < PORT_DRAWS, "$second was refused beside a listener on $first, on $PORT_DRAWS ports: $refusals")
    }
}

/** Null once both listen, or what the second bind was refused with. */
private suspend fun bothListen(
    first: IpAddress,
    second: IpAddress,
): Throwable? {
    val a = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
    val b = PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked()))
    return try {
        a.bind(BindTo.at(first, LocalPort.Ephemeral))
        try {
            b.bind(BindTo.at(second, LocalPort.At(a.port())))
            assertEquals(a.port(), b.port())
            null
        } catch (refused: TransportException) {
            refused
        }
    } finally {
        a.close()
        b.close()
    }
}
