@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.EAI_AGAIN
import platform.posix.EAI_NONAME
import platform.posix.NI_MAXHOST
import platform.posix.NI_NUMERICHOST
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getnameinfo
import platform.posix.memset
import platform.posix.sockaddr
import platform.posix.socklen_t

/** A [BlockingHostResolver] running [lookup] the way every POSIX resolver does: on [LOOKUP_THREADS] threads at most. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun blockingLookupResolver(
    networkNow: suspend () -> AskedOn,
    lookup: (name: Host.Name) -> Resolution,
): HostResolver = BlockingHostResolver(Dispatchers.IO.limitedParallelism(LOOKUP_THREADS), networkNow, lookup)

/** The POSIX lookup: `getaddrinfo`, every record, which blocks its thread. A link-local scope is not carried. */
internal object PosixLookup {
    /**
     * `EAI_AGAIN` is the resolver failing to answer, which a retry may cure. `EAI_NONAME` is glibc's word for an NXDOMAIN, and also for a
     * server that answers FORMERR (measured with 2.43), so it does not say that the name does not exist.
     */
    private fun failureOf(code: Int): ResolveFailure =
        when (code) {
            EAI_NONAME -> ResolveFailure.Unexplained
            EAI_AGAIN -> ResolveFailure.TimedOut
            else -> ResolveFailure.Os(code)
        }

    fun lookup(name: Host.Name): Resolution =
        memScoped {
            val hints = alloc<addrinfo>()
            memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
            hints.ai_family = AF_UNSPEC
            hints.ai_socktype = SOCK_STREAM
            val result = allocPointerTo<addrinfo>()
            val ret = getaddrinfo(name.lookup, null, hints.ptr, result.ptr)
            if (ret != 0) {
                return@memScoped Resolution.Failed(name, failureOf(ret))
            }
            val head = result.value ?: return@memScoped Resolution.NoAddress(name)
            try {
                val records = ArrayList<IpAddress>()
                var node: CPointer<addrinfo>? = head
                while (node != null) {
                    val entry = node.pointed
                    entry.ai_addr?.let { collect(it, entry.ai_addrlen, records) }
                    node = entry.ai_next
                }
                resolvedInOrder(records, name)
            } finally {
                freeaddrinfo(head)
            }
        }

    /** `getnameinfo` with `NI_NUMERICHOST` renders the literal for either family, scope included. */
    fun MemScope.collect(
        address: CPointer<sockaddr>,
        length: socklen_t,
        into: MutableList<IpAddress>,
    ) {
        when (address.pointed.sa_family.toInt()) {
            AF_INET, AF_INET6 -> Unit
            else -> return
        }
        val text = allocArray<ByteVar>(NI_MAXHOST)
        if (getnameinfo(address, length, text, NI_MAXHOST.convert(), null, 0.convert(), NI_NUMERICHOST) == 0) {
            into += ipAddressesOf(listOf(text.toKString()))
        }
    }
}
