@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.transport.nwresolve.nw_helper_resolve_cancel
import com.ditchoom.transport.nwresolve.nw_helper_resolve_start
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

internal actual fun platformHostResolver(): HostResolver = firstFamilyResolver

private val firstFamilyResolver = DnsServiceHostResolver(Families.First)

/** Which families' answers a lookup waits for, as `nw_resolve.h` numbers them. */
private enum class Families(
    val code: Int,
) {
    /** The first one that has an address, and 50 ms more for the other (RFC 8305 section 3). */
    First(0),
    Every(1),
}

/**
 * [platformHostResolver], waiting for both families: an answer of one alone is no answer. A connect may start with the first family that is
 * there; what a network makes of IPv6 addresses is known only once the IPv6 answer has come.
 */
internal val everyFamilyResolver: HostResolver = DnsServiceHostResolver(Families.Every)

/** The longest a lookup runs before it is [ResolveFailure.TimedOut]. */
private const val LOOKUP_TIMEOUT_MS = 15_000

/**
 * DNS-SD (`DNSServiceGetAddrInfo`, the resolver behind `getaddrinfo` and Network.framework): the lookup runs
 * in mDNSResponder and calls back on a private dispatch queue, so no thread waits for it, and cancelling
 * deallocates the query without waiting for an answer.
 *
 * mDNSResponder answers "No Such Record" for a name that does not exist, for a SERVFAIL and for a question it gave up on, and passes no
 * response code on: a lookup without an address is [ResolveFailure.Unexplained].
 */
private class DnsServiceHostResolver(
    private val families: Families,
) : HostResolver {
    override suspend fun resolve(name: Host.Name): Resolution =
        suspendCancellableCoroutine { continuation ->
            val query =
                nw_helper_resolve_start(name.lookup, families.code, LOOKUP_TIMEOUT_MS) { addresses, status, raw ->
                    val answer =
                        when (status) {
                            STATUS_ANSWERED -> {
                                val records = ipAddressesOf(addresses.orEmpty().map { it as String })
                                resolvedInOrder(records, name)
                            }
                            STATUS_NO_ADDRESS -> Resolution.Failed(name, ResolveFailure.Unexplained)
                            STATUS_TIMED_OUT -> Resolution.Failed(name, ResolveFailure.TimedOut)
                            else -> Resolution.Failed(name, ResolveFailure.Os(raw))
                        }
                    continuation.resume(answer)
                }
            continuation.invokeOnCancellation { nw_helper_resolve_cancel(query) }
        }

    private companion object {
        const val STATUS_ANSWERED = 0
        const val STATUS_NO_ADDRESS = 1
        const val STATUS_TIMED_OUT = 2
    }
}
