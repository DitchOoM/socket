package com.ditchoom.transport

import com.ditchoom.address.Host
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolFamily
import java.net.StandardProtocolFamily
import java.net.UnknownHostException
import java.nio.channels.DatagramChannel

/**
 * The JDK resolver, every record: `getAllByName`, on a lookup thread the caller can cancel its wait for ([BlockingHostResolver]).
 *
 * A failure is one exception whatever the reason, with the system's words, in the user's language, as the only difference: so it is
 * [ResolveFailure.Unexplained], never a name that does not exist.
 */
internal val JvmHostResolver: HostResolver = jvmHostResolver(InetAddress::getAllByName)

/** [JvmHostResolver] over [query], which is asked for the name as written: with the dot of an absolute one. */
internal fun jvmHostResolver(query: (String) -> Array<InetAddress>): HostResolver =
    blockingLookupResolver({ onRouteThread(::networkOfThisHost) }) { name ->
        try {
            val records = query(name.lookup)
            resolvedInOrder(ipAddressesOf(records.map { it.hostAddress }), name)
        } catch (_: UnknownHostException) {
            Resolution.Failed(name, ResolveFailure.Unexplained)
        }
    }

/** A [BlockingHostResolver] running [lookup] the way every JVM resolver does: on [LOOKUP_THREADS] threads at most. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun blockingLookupResolver(
    networkNow: suspend () -> AskedOn,
    lookup: (name: Host.Name) -> Resolution,
): HostResolver = BlockingHostResolver(Dispatchers.IO.limitedParallelism(LOOKUP_THREADS), networkNow, lookup)

/** Its own thread, not one of the lookups', which may all be waiting for a DNS server: the question for the network never waits. */
@OptIn(ExperimentalCoroutinesApi::class)
private val routeThread: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

internal suspend fun onRouteThread(networkNow: () -> AskedOn): AskedOn = withContext(routeThread) { networkNow() }

/**
 * The addresses this host would send from ([AskedOn.towards]). The JDK has one exception for every refusal of a connect, so a family that
 * cannot be connected is one without a route.
 */
internal fun networkOfThisHost(): AskedOn =
    try {
        val families = listOf(StandardProtocolFamily.INET, StandardProtocolFamily.INET6)
        AskedOn.DefaultNetwork(ipAddressesOf(families.zip(AskedOn.towards).flatMap { (family, to) -> sourceTo(family, to) }).toSet())
    } catch (_: IOException) {
        AskedOn.Unseen
    } catch (_: SecurityException) {
        AskedOn.Unseen
    }

private fun sourceTo(
    family: ProtocolFamily,
    address: String,
): List<String> {
    val channel =
        try {
            DatagramChannel.open(family)
        } catch (_: UnsupportedOperationException) {
            return emptyList()
        }
    return channel.use {
        try {
            it.connect(InetSocketAddress(InetAddress.getByName(address), AskedOn.DNS_PORT))
            listOf((it.localAddress as InetSocketAddress).address.hostAddress)
        } catch (_: IOException) {
            emptyList()
        }
    }
}
