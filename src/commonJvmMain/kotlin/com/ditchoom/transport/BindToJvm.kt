package com.ditchoom.transport

import com.ditchoom.address.SocketAddress
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Stack
import java.net.InetAddress
import java.net.InetSocketAddress

/** The JVM address of this endpoint: its literal is parsed, never resolved. */
@InternalSocketApi
fun SocketAddress.toInetSocketAddress(): InetSocketAddress = InetSocketAddress(InetAddress.getByName(ip.toString()), port.number)

/**
 * The socket address a JVM or Android bind opens for [this]. A literal is parsed, never resolved. [Stack.V6Only] binds the IPv6
 * wildcard: the JDK has no IPV6_V6ONLY option, so where the system's wildcard is dual-stack it takes IPv4 too.
 */
@InternalSocketApi
fun BindTo.toInetSocketAddress(): InetSocketAddress {
    val number =
        when (val p = port) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> p.port.number
        }
    return when (val a = address) {
        is BindAddress.AnyAddress ->
            when (a.stack) {
                Stack.Dual -> InetSocketAddress(number)
                Stack.V4Only -> InetSocketAddress(InetAddress.getByName("0.0.0.0"), number)
                Stack.V6Only -> InetSocketAddress(InetAddress.getByName("::"), number)
            }
        is BindAddress.Loopback ->
            InetSocketAddress(InetAddress.getByName(if (a.family == IpFamily.V4) "127.0.0.1" else "::1"), number)
        is BindAddress.At -> InetSocketAddress(InetAddress.getByName(a.address.toString()), number)
    }
}
