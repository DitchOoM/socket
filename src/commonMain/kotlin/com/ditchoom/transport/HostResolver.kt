@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.within
import com.ditchoom.outcome.Value
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** What a [HostResolver] answered for a name. */
sealed interface Resolution {
    /** The addresses, in the order to try. Never empty: an empty answer is [NoAddress]. */
    @Value
    class Resolved(
        val candidates: List<IpAddress>,
    ) : Resolution {
        init {
            require(candidates.isNotEmpty()) { "a resolved answer carries at least one address" }
        }
    }

    /** The resolver answered, and the name has no address. */
    @Value
    class NoAddress(
        val name: Host.Name,
    ) : Resolution

    /** The resolver could not answer, for [why]. */
    @Value
    class Failed(
        val name: Host.Name,
        val why: ResolveFailure,
    ) : Resolution
}

/** Why a [HostResolver] could not answer. A caller's own cancellation is not one: it cancels the caller. */
sealed interface ResolveFailure {
    /** The resolver answered that the name does not exist. For a resolver of your own that can tell; the system's own cannot: see [Unexplained]. */
    data object NotFound : ResolveFailure

    /**
     * The resolver gave no address and does not say why: the name may not exist, or its lookup may have failed. No system's own resolver
     * says more than this: a DNS server that fails reads as a name that does not exist.
     */
    data object Unexplained : ResolveFailure

    /** The device has no network, so no resolver could be asked. */
    data object NoNetwork : ResolveFailure

    /** The resolver did not answer within its own bound, or reported a temporary failure. */
    data object TimedOut : ResolveFailure

    /** The name was never asked for: as many lookups as run at once were waiting for their answers until the caller's time was up. */
    data object NotAsked : ResolveFailure

    /** This platform has no resolver (a browser). */
    data object Unsupported : ResolveFailure

    /** The OS resolver failed with [code], which none of the cases above names. */
    @Value
    class Os(
        val code: Int,
    ) : ResolveFailure
}

/** Turns a name into every address it stands for. */
fun interface HostResolver {
    suspend fun resolve(name: Host.Name): Resolution

    companion object {
        /**
         * This platform's own resolver: every record it returns, in [happyEyeballsOrder]. `localhost` and `*.localhost`
         * are loopback without a query (RFC 6761 §6.3), IPv4 first, as most local servers listen there.
         */
        fun platform(): HostResolver = LoopbackForLocalhost
    }
}

private object LoopbackForLocalhost : HostResolver {
    private val loopback = Resolution.Resolved(listOf(IpAddress.LoopbackV4, IpAddress.LoopbackV6))

    override suspend fun resolve(name: Host.Name): Resolution =
        if (name.ascii == "localhost" || name.ascii.endsWith(".localhost")) loopback else platformHostResolver().resolve(name)
}

internal expect fun platformHostResolver(): HostResolver

/**
 * RFC 8305 §4. The resolver's order within a family is kept (the OS already applied RFC 6724), and
 * the families are interleaved starting with the family of the first address, so a family whose
 * every address is unreachable costs one attempt rather than all of them.
 */
@InternalSocketApi
fun happyEyeballsOrder(candidates: List<IpAddress>): List<IpAddress> {
    if (candidates.size < 2) return candidates
    val first = candidates.first().family
    val preferred = candidates.filter { it.family == first }
    val other = candidates.filter { it.family != first }
    val ordered = ArrayList<IpAddress>(candidates.size)
    for (i in 0 until maxOf(preferred.size, other.size)) {
        if (i < preferred.size) ordered += preferred[i]
        if (i < other.size) ordered += other[i]
    }
    return ordered
}

/** The addresses among the platform's printed [literals], in order; a record this parser does not know is dropped. */
internal fun ipAddressesOf(literals: Iterable<String>): List<IpAddress> =
    buildList {
        for (literal in literals) {
            when (val parsed = IpAddress.parse(literal)) {
                is IpParse.Parsed -> add(parsed.address)
                is IpParse.Invalid -> Unit
            }
        }
    }

/** A platform resolver's raw records as an answer: interleaved, or [Resolution.NoAddress] when there are none. */
@InternalSocketApi
fun resolvedInOrder(
    records: List<IpAddress>,
    name: Host.Name,
): Resolution = if (records.isEmpty()) Resolution.NoAddress(name) else Resolution.Resolved(happyEyeballsOrder(records))

/** How a connect turns a name into the addresses it tries. */
sealed interface NameResolution {
    /**
     * The platform's own way. On Apple, Network.framework resolves the name and races the families
     * itself; everywhere else the connect asks [HostResolver.platform] and makes one attempt per
     * address, in order.
     */
    data object Platform : NameResolution

    /**
     * The given resolver's candidates, one attempt per address in the order given, on every
     * platform. TLS sends the name, not the address, and checks the certificate against it.
     */
    @Value
    class Via(
        val resolver: HostResolver,
    ) : NameResolution
}

/**
 * The addresses a connect to [host] tries, in order: a literal is its own one address and is never resolved; a name without
 * any is a [TransportException] of [TransportFailure.UnknownHost].
 *
 * Public because a QUIC connect resolves at its own entry rather than inside each platform's
 * connection builder: quiche is handed a literal endpoint and the name separately, so the name has to
 * become addresses one level above the backend.
 */
@InternalSocketApi
suspend fun NameResolution.candidatesFor(host: Host): List<IpAddress> =
    when (host) {
        is Host.Literal -> listOf(host.address)
        is Host.Name -> candidatesFor(host, AllowedNetworks.All)
    }

/** How long a connect waits for a name. */
@InternalSocketApi
fun interface NameBound {
    /** What [lookup] answers, or [late] when the bound passes first. */
    suspend fun bounded(
        late: () -> Nothing,
        lookup: suspend () -> List<IpAddress>,
    ): List<IpAddress>
}

/**
 * The endpoints a connect to [to] tries, in order: its own for [Dial.Endpoints], else each address of its host on its port. A name
 * without an answer within [bound], this config's connect timeout on its own clocks, is [ResolveFailure.TimedOut], or
 * [ResolveFailure.NotAsked] when its lookup never began.
 */
@InternalSocketApi
suspend fun TransportConfig.endpointsOf(
    to: Dial,
    bound: NameBound = NameBound { late, lookup -> clocks.monotonic.within(connectTimeout, late, lookup) },
): List<SocketAddress> =
    when (to) {
        is Dial.Endpoints -> to.all
        is Dial.HostPort -> candidatesWithin(bound, to.host).map { SocketAddress(it, to.port) }
    }

private suspend fun TransportConfig.candidatesWithin(
    bound: NameBound,
    host: Host,
): List<IpAddress> =
    when (host) {
        is Host.Literal -> listOf(host.address)
        is Host.Name -> {
            val wait = NameWait()
            val lookup: suspend () -> List<IpAddress> = {
                bound.bounded({ throw TransportException(TransportFailure.UnknownHost.ResolveFailed(host, wait.unanswered())) }) {
                    withContext(wait) { nameResolution.candidatesFor(host, networks) }
                }
            }
            when (nameResolution) {
                NameResolution.Platform -> lookedUpAsThisDeviceSays(lookup)
                // It answers for a network of its own, which may not be this device's; it can say [ResolveFailure.NoNetwork] itself.
                is NameResolution.Via -> lookup()
            }
        }
    }

private suspend fun NameResolution.candidatesFor(
    name: Host.Name,
    networks: AllowedNetworks,
): List<IpAddress> {
    val recorder = currentCoroutineContext()[ConnectRecorder] ?: return resolve(name)
    val onChoice = this is NameResolution.Via && resolver is NetworkResolver
    if (networks != AllowedNetworks.All && !onChoice && name != Host.Localhost) recorder.lookedUpOffChoice(name.ascii, networks)
    val since = recorder.resolving(name.ascii)
    return resolve(name).also { recorder.resolved(name.ascii, it, since) }
}

private suspend fun NameResolution.resolve(name: Host.Name): List<IpAddress> {
    val resolver =
        when (this) {
            NameResolution.Platform -> HostResolver.platform()
            is NameResolution.Via -> resolver
        }
    return when (val answer = resolver.resolve(name)) {
        is Resolution.Resolved -> answer.candidates
        is Resolution.NoAddress -> throw TransportException(TransportFailure.UnknownHost.NoAddress(name))
        is Resolution.Failed -> throw TransportException(TransportFailure.UnknownHost.ResolveFailed(name, answer.why))
    }
}
