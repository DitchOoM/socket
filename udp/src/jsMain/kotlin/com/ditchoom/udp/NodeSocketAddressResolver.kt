package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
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
        host: Host,
        port: Port,
    ): SocketAddress {
        // A literal needs no DNS.
        val name =
            when (host) {
                is Host.Literal -> return SocketAddress(host.address, port)
                is Host.Name -> host.lookup
            }

        val numericAddress =
            suspendCancellableCoroutine { cont ->
                dnsLookup(name) { error, address, _ ->
                    if (!cont.isCompleted) {
                        if (error != null || address == null) {
                            cont.resumeWithException(
                                SocketAddressResolutionException("DNS lookup failed for '$name': $error"),
                            )
                        } else {
                            cont.resume(address)
                        }
                    }
                }
            }
        return SocketAddress(IpAddress(numericAddress), port)
    }
}

/** A `dns.lookup` failure — the host could not be resolved to a numeric address. */
internal class SocketAddressResolutionException(
    message: String,
) : RuntimeException(message)
