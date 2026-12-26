@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

internal actual fun platformHostResolver(): HostResolver = NodeHostResolver

/** Node's `dns.lookup` with every record; a browser has no resolver to offer. */
internal object NodeHostResolver : HostResolver {
    override suspend fun resolve(name: Host.Name): Resolution {
        if (!isNodeJs) return Resolution.Failed(name, ResolveFailure.Unsupported)
        return suspendCancellableCoroutine { cont ->
            lookupAll(name.lookup) { error, records ->
                if (cont.isCompleted) return@lookupAll
                if (error != null) {
                    cont.resume(Resolution.Failed(name, failureOf(error.code as? String)))
                } else {
                    val list = ipAddressesOf((records as Array<dynamic>).map { it.address as String })
                    cont.resume(resolvedInOrder(list, name))
                }
            }
        }
    }
}

/** Node's `dns` error codes. ENOTFOUND is also what a lookup that failed is told as (dns.html, `dns.lookup`: "such as no available file descriptors"). */
private fun failureOf(code: String?): ResolveFailure =
    when (code) {
        "ENOTFOUND", "ENODATA" -> ResolveFailure.Unexplained
        "ETIMEOUT", "ETIMEDOUT", "EAI_AGAIN" -> ResolveFailure.TimedOut
        "ECONNREFUSED", "ENETUNREACH" -> ResolveFailure.NoNetwork
        else -> ResolveFailure.Os(-1)
    }

@Suppress("UNUSED_PARAMETER")
private fun lookupAll(
    host: String,
    callback: (dynamic, dynamic) -> Unit,
) {
    nodeModule("dns").lookup(host, js("({ all: true, verbatim: true })"), callback)
}
