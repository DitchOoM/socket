package com.ditchoom.transport

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.ditchoom.address.Host
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.UnknownHostException

/**
 * `InetAddress.getAllByName` on the lookup threads, on every API level ([BlockingHostResolver]).
 *
 * Not `android.net.DnsResolver`, which API 29 has: it takes an executor and a cancel, but it waits for its answer on the main thread's
 * message queue on every level that has it (29 to 37), its `rawQuery` too, so a main thread that waits for the lookup never gets it.
 * Both ask the same resolver (netd) on the process's network, the one it is bound to or the default.
 *
 * That a name does not exist cannot be told here. bionic answers `EAI_NODATA` whenever netd gave no address (`android_getaddrinfo_proxy`):
 * for an NXDOMAIN, a SERVFAIL and a DNS server that is gone. `android_res_nquery` of the NDK (API 29) has the answer's own code.
 */
internal actual fun platformHostResolver(): HostResolver = ThisRuntimesResolver

/** An app's unit tests run this on a desktop JVM, over an android.jar of stubs whose SDK level is 0: there the JDK's resolver answers. */
private val ThisRuntimesResolver: HostResolver =
    when (Build.VERSION.SDK_INT) {
        0 -> JvmHostResolver
        else ->
            blockingLookupResolver({ onRouteThread(::defaultNetworkNow) }) { name ->
                androidLookup(name, InetAddress::getAllByName, ::defaultNetworkNow)
            }
    }

internal actual suspend fun networkNow(): AskedOn =
    when (Build.VERSION.SDK_INT) {
        0 -> onRouteThread(::networkOfThisHost)
        else -> onRouteThread(::defaultNetworkNow)
    }

/** A resolver that asks one network by [query], its `Network.getAllByName`. */
@InternalSocketApi
fun networkResolver(query: (String) -> Array<InetAddress>): NetworkResolver =
    object : NetworkResolver {
        private val lookups =
            blockingLookupResolver({ onRouteThread(::defaultNetworkNow) }) { androidLookup(it, query, ::defaultNetworkNow) }

        override suspend fun resolve(name: Host.Name): Resolution = lookups.resolve(name)
    }

/** One lookup of [name] with [query], and what its refusal says; [network] is asked only after one. */
internal fun androidLookup(
    name: Host.Name,
    query: (String) -> Array<InetAddress>,
    network: () -> AskedOn,
): Resolution =
    try {
        resolvedInOrder(ipAddressesOf(query(name.lookup).map { it.hostAddress.orEmpty() }), name)
    } catch (_: UnknownHostException) {
        val why =
            when (val on = network()) {
                is AskedOn.DefaultNetwork -> if (on.sources.isEmpty()) ResolveFailure.NoNetwork else ResolveFailure.Unexplained
                AskedOn.Unseen -> ResolveFailure.Unexplained
            }
        Resolution.Failed(name, why)
    } catch (_: SecurityException) {
        // The app has no android.permission.INTERNET.
        Resolution.Failed(name, ResolveFailure.Os(OsConstants.EACCES))
    }

/**
 * The address this device would send from to a public address of each family, which is another one on another network. The kernel is asked
 * for a route, as bionic's own resolver does: a datagram connect sends nothing.
 */
private fun defaultNetworkNow(): AskedOn =
    try {
        val families = listOf(OsConstants.AF_INET, OsConstants.AF_INET6)
        AskedOn.DefaultNetwork(ipAddressesOf(families.zip(AskedOn.towards).flatMap { (family, to) -> sourceTo(family, to) }).toSet())
    } catch (_: ErrnoException) {
        AskedOn.Unseen
    } catch (_: SocketException) {
        AskedOn.Unseen
    }

/** The source address towards [address], or none when there is no route; any other refusal is thrown, as it says nothing of the network. */
private fun sourceTo(
    family: Int,
    address: String,
): List<String> {
    val socket =
        try {
            Os.socket(family, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAFNOSUPPORT) return emptyList()
            throw e
        }
    return try {
        Os.connect(socket, InetAddress.getByName(address), AskedOn.DNS_PORT)
        listOf((Os.getsockname(socket) as InetSocketAddress).address.hostAddress.orEmpty())
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.ENETUNREACH && e.errno != OsConstants.EHOSTUNREACH) throw e
        emptyList()
    } finally {
        Os.close(socket)
    }
}
