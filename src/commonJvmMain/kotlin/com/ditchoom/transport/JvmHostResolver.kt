package com.ditchoom.transport

import com.ditchoom.address.Host
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * The JDK resolver, every record: `getAllByName`, on one of [RESOLVER_PARALLELISM] threads the caller can
 * cancel its wait for. The lookup itself cannot be interrupted (the JDK sits in the native resolver), so
 * see [BlockingHostResolver].
 */
internal val JvmHostResolver: HostResolver = jvmHostResolver(InetAddress::getAllByName)

/** [JvmHostResolver] over [query], which is asked for the name as written: with the dot of an absolute one. */
internal fun jvmHostResolver(query: (String) -> Array<InetAddress>): HostResolver =
    blockingLookupResolver { name ->
        try {
            val records = query(name.lookup)
            resolvedInOrder(ipAddressesOf(records.map { it.hostAddress }), name)
        } catch (_: UnknownHostException) {
            Resolution.Failed(name, ResolveFailure.NotFound)
        }
    }

/** A [BlockingHostResolver] running [lookup] the way every JVM resolver does: on [RESOLVER_PARALLELISM] threads of its own. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun blockingLookupResolver(lookup: (name: Host.Name) -> Resolution): HostResolver =
    BlockingHostResolver(Dispatchers.IO.limitedParallelism(RESOLVER_PARALLELISM), lookup)
