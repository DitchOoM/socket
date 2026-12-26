package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.ResolveFailure
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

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
                is Host.Name -> host
            }
        val answer =
            suspendCancellableCoroutine<Looked> { cont ->
                dnsLookup(name.lookup) { error, address, _ ->
                    if (!cont.isCompleted) {
                        cont.resume(
                            if (error != null ||
                                address == null
                            ) {
                                Looked.Failed(lookupFailureOf(error.asDynamic()?.code))
                            } else {
                                Looked.Found(address)
                            },
                        )
                    }
                }
            }
        return when (answer) {
            is Looked.Found -> SocketAddress(IpAddress(answer.address), port)
            is Looked.Failed -> name.notResolved(answer.why)
        }
    }
}

/** What a `dns.lookup` said. */
private sealed interface Looked {
    class Found(
        val address: String,
    ) : Looked

    class Failed(
        val why: ResolveFailure,
    ) : Looked
}

/** What Node's `dns` error [code] says of the name. */
internal fun lookupFailureOf(code: dynamic): ResolveFailure =
    when (code) {
        "ENOTFOUND", "ENODATA" -> ResolveFailure.NotFound
        "ETIMEOUT", "ETIMEDOUT", "EAI_AGAIN" -> ResolveFailure.TimedOut
        "ECONNREFUSED", "ENETUNREACH" -> ResolveFailure.NoNetwork
        else -> ResolveFailure.Os(-1)
    }
