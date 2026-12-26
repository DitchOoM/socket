package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.ResolveFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException

/**
 * The JVM/Android hostname resolver installed as [SocketAddress.resolve]'s (RFC §10.1: DNS happens once, out of
 * band). Numeric literals resolve on the caller's thread with no lookup and no dispatcher hop
 * ([isAddressLiteral]); a hostname performs real DNS via [InetAddress.getByName], offloaded to
 * [Dispatchers.IO] and kept cancellation-correct with [runInterruptible]. Either way the result is an [InternedJvmSocketAddress] that owns its
 * [InetSocketAddress] for zero-alloc reuse as a send target.
 */
@ExperimentalDatagramApi
internal object JvmSocketAddressResolver {
    suspend fun resolve(
        host: Host,
        port: Port,
    ): SocketAddress = resolve(host, port, InetAddress::getByName)

    /** [resolve] with the lookup it makes named: a test sees the text a name is asked for (the dot of an absolute one is in it). */
    internal suspend fun resolve(
        host: Host,
        port: Port,
        lookup: (String) -> InetAddress,
    ): SocketAddress =
        when (host) {
            is Host.Literal -> {
                val address = host.address.withIndexedZone()
                // A zone no interface has: the JDK makes no address of it, and the zone is still there for whoever reads the answer.
                if (address.hasNamedZone()) {
                    SocketAddress(address, port)
                } else {
                    InternedJvmSocketAddress(InetSocketAddress(InetAddress.getByName(address.toString()), port.number))
                }
            }
            is Host.Name ->
                try {
                    resolveWith(host.lookup, port.number, lookup)
                } catch (_: UnknownHostException) {
                    host.notResolved(ResolveFailure.NotFound)
                }
        }

    /** [resolve] with the lookup it makes named, so a test can see which thread runs it. */
    internal suspend fun resolveWith(
        host: String,
        port: Int,
        lookup: (String) -> InetAddress,
    ): SocketAddress {
        require(port in 0..65535) { "port out of range: $port" }
        val address =
            if (isAddressLiteral(host)) {
                // getByName checks a literal's format and parses it; it never asks DNS.
                lookup(host)
            } else {
                runInterruptible(Dispatchers.IO) { lookup(host) }
            }
        return InternedJvmSocketAddress(InetSocketAddress(address, port))
    }

    /**
     * True for a dotted-quad IPv4 literal or anything with a colon, which [InetAddress.getByName] only
     * ever parses as an IPv6 literal (failing fast if it is not one). Anything else, including the
     * rarer IPv4 short forms, takes the off-thread path, which is merely slower.
     */
    private fun isAddressLiteral(host: String): Boolean {
        if (host.indexOf(':') >= 0) return true
        var dots = 0
        for (c in host) {
            when (c) {
                '.' -> dots++
                in '0'..'9' -> Unit
                else -> return false
            }
        }
        return dots == IPV4_DOTS
    }

    private const val IPV4_DOTS = 3
}
