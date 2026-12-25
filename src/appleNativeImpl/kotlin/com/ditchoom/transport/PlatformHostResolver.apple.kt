@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.transport.nwresolve.nw_helper_resolve_cancel
import com.ditchoom.transport.nwresolve.nw_helper_resolve_start
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

internal actual fun platformHostResolver(): HostResolver = DnsServiceHostResolver

/** The longest a lookup runs before it is [ResolveFailure.TimedOut]. */
private const val LOOKUP_TIMEOUT_MS = 15_000

/**
 * DNS-SD (`DNSServiceGetAddrInfo`, the resolver behind `getaddrinfo` and Network.framework): the lookup runs
 * in mDNSResponder and calls back on a private dispatch queue, so no thread waits for it, and cancelling
 * deallocates the query without waiting for an answer.
 */
private object DnsServiceHostResolver : HostResolver {
    override suspend fun resolve(name: Host.Name): Resolution =
        suspendCancellableCoroutine { continuation ->
            val query =
                nw_helper_resolve_start(name.lookup, LOOKUP_TIMEOUT_MS) { addresses, status, raw ->
                    val answer =
                        when (status) {
                            STATUS_ANSWERED -> {
                                val records = ipAddressesOf(addresses.orEmpty().map { it as String })
                                resolvedInOrder(records, name)
                            }
                            STATUS_NOT_FOUND -> Resolution.Failed(name, ResolveFailure.NotFound)
                            STATUS_TIMED_OUT -> Resolution.Failed(name, ResolveFailure.TimedOut)
                            else -> Resolution.Failed(name, ResolveFailure.Os(raw))
                        }
                    continuation.resume(answer)
                }
            continuation.invokeOnCancellation { nw_helper_resolve_cancel(query) }
        }

    private const val STATUS_ANSWERED = 0
    private const val STATUS_NOT_FOUND = 1
    private const val STATUS_TIMED_OUT = 2
}
