package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The Node.js hostname resolver behind [UdpSocket.resolve] (RFC §10.1: DNS happens once, out of band).
 * Numeric literals resolve synchronously with no lookup; a hostname performs
 * real DNS via Node's `dns.lookup`, which runs off the event loop and returns a **numeric** address —
 * so the resulting [SocketAddress] always owns a numeric host for zero-alloc reuse as a send target.
 */
@ExperimentalDatagramApi
internal object NodeSocketAddressResolver {
    suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress {
        require(port in 0..65535) { "port out of range: $port" }
        // Literal fast path — no DNS. A host that is no literal falls through to dns.lookup.
        when (val parsed = IpAddress.parse(host)) {
            is IpParse.Parsed -> return SocketAddress(parsed.address, Port(port))
            is IpParse.Invalid -> Unit
        }

        val numericAddress =
            suspendCancellableCoroutine { cont ->
                dnsLookup(host) { error, address, _ ->
                    if (!cont.isCompleted) {
                        if (error != null || address == null) {
                            cont.resumeWithException(
                                SocketAddressResolutionException("DNS lookup failed for '$host': $error"),
                            )
                        } else {
                            cont.resume(address)
                        }
                    }
                }
            }
        return SocketAddress(IpAddress(numericAddress), Port(port))
    }
}

/** A `dns.lookup` failure — the host could not be resolved to a numeric address. */
internal class SocketAddressResolutionException(
    message: String,
) : RuntimeException(message)
