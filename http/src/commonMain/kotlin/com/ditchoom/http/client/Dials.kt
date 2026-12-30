@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalHttpApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.io.Clocks
import com.ditchoom.io.Droppable
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.DialledAhead
import com.ditchoom.tcp.NetworkTime
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.dialAhead
import com.ditchoom.tcp.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Pumped
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CoroutineDispatcher

/** How the client learns which version an origin speaks over TCP. */
internal sealed interface Learns {
    /** It is told: HTTP/1.1, unless the call asks for HTTP/2 with prior knowledge. */
    object ByAssumption : Learns

    /** The server picks in the TLS handshake (ALPN): the dial comes before the machine. */
    class ByHandshake(
        val dial: suspend (offer: List<ApplicationProtocol>) -> Picked,
    ) : Learns
}

/**
 * What a dial whose server picks the version came to. A link that is up is its dial's until a session's run takes it: dropping what it `holds`
 * closes it when none did (no session is to run on it, or the one that was to ended before its first run).
 */
internal sealed interface Picked {
    /** The link is up and speaks HTTP/2: [transport]'s first run is on it. */
    class Http2(
        val transport: Transport,
        val holds: Droppable,
    ) : Picked

    /** The link is up and speaks HTTP/1.1: the server picked it, or picked nothing. */
    class Http11(
        val transport: Transport,
        val holds: Droppable,
    ) : Picked

    /** No link: unreachable, refused, untrusted. */
    class Failed(
        val why: Failure,
    ) : Picked
}

/** Where a client's TCP connections come from: sockets with TLS per origin, or a test's transports. One place for every origin. */
internal interface Dials {
    /** Every connection the client makes shares it. */
    val clock: Clock

    /** What tells the time the device slept, which [clock] does not count. */
    val calendar: Calendar

    val memory: BufferFactory

    fun watch(): Watch

    /** Where the client's connections run, given the dispatcher [own] it would use otherwise. */
    fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher

    fun learns(origin: Origin): Learns

    /** The transport each connection to [origin] dials itself on, when the version is known: [offer] is what TLS offers. */
    fun known(
        origin: Origin,
        offer: ApplicationProtocol,
    ): Transport
}

/** Every origin through one transport, or one made per origin: a client on a transport its caller built (a test's, a replay's). */
internal class TransportDials(
    private val shared: Transport,
    private val of: (Origin) -> Transport,
) : Dials {
    constructor(one: Transport) : this(one, { one })

    override val clock: Clock get() = shared.clock
    override val calendar: Calendar get() = Calendar.None
    override val memory: BufferFactory get() = shared.memory

    override fun watch(): Watch = shared.watch()

    override fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher = if (shared is Pumped) shared.pumpedOn(own) else own

    override fun learns(origin: Origin): Learns = Learns.ByAssumption

    override fun known(
        origin: Origin,
        offer: ApplicationProtocol,
    ): Transport = of(origin)
}

/** Every connection on a transport [to] makes, HTTP/1.1, with what the owner's [config] shares: a test kit's run of an app gives its own. */
internal class GivenDials(
    private val config: TransportConfig,
    private val tls: TlsByOrigin,
    private val to: (Dial, ClientTls) -> Transport,
) : Dials {
    override val clock: Clock get() = config.clocks.monotonic
    override val calendar: Calendar get() = Calendar.Is(config.clocks.wall)
    override val memory: BufferFactory get() = config.bufferFactory

    override fun watch(): Watch = config.watch

    // A simulated network's config runs everything in the test's time; a real one's gives a pool of threads.
    override fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher = config.endWork

    override fun learns(origin: Origin): Learns = Learns.ByAssumption

    override fun known(
        origin: Origin,
        offer: ApplicationProtocol,
    ): Transport =
        when (origin) {
            is Origin.Http -> to(origin.dial, ClientTls.Plaintext)
            is Origin.Https -> to(origin.dial, tls.overTcp(origin).withApplicationProtocols(offer))
        }
}

/** What the client's settings say of an origin's TLS: one statement, whatever version its connections speak. */
@InternalHttpApi
public sealed interface OriginTls {
    /** [HttpSettings.withTls]'s. */
    public class Config(
        public val config: TlsConfig,
    ) : OriginTls

    /** A check that only the connector of HTTP/3 can make, [check], which its module gave: the origin is never reached over TCP. */
    public class Http3Alone(
        public val check: OwnCheck,
    ) : OriginTls
}

/** A check of the server as the module of an HTTP version writes it: this module hands it back to that module's connector, unread. */
@InternalHttpApi
public interface OwnCheck

/** The TLS a client opens an origin with: its own for a few, one for the rest. The last word for an origin is the only one. */
internal class TlsByOrigin(
    private val rest: OriginTls,
    private val own: Map<Origin.Https, OriginTls>,
) {
    fun of(origin: Origin.Https): OriginTls = own[origin] ?: rest

    /** What a TCP connection to [origin] opens with. A [Site] opens none to an origin of [OriginTls.Http3Alone]; the strictest stands there. */
    fun overTcp(origin: Origin.Https): TlsConfig =
        when (val tls = of(origin)) {
            is OriginTls.Config -> tls.config
            is OriginTls.Http3Alone -> TlsConfig.Default
        }

    fun withRest(tls: OriginTls): TlsByOrigin = TlsByOrigin(tls, own)

    fun with(
        origin: Origin.Https,
        tls: OriginTls,
    ): TlsByOrigin = TlsByOrigin(rest, own + (origin to tls))
}

/** Sockets: the operating system's, or a test network's. */
internal class SocketDials(
    private val config: TransportConfig,
    private val tls: TlsByOrigin,
    private val reach: Reach,
    settings: HttpSettings,
) : Dials {
    /** What an HTTP/1.1 connection holds for a block that does not read. */
    private val http11Holds = minOf(settings.heldBytes, config.heldBytes)

    // An HTTP/2 connection holds what its windows allow for all its blocks together: its session says so to the transport.
    private val http11 = config.withHeldBytes(http11Holds)

    // Reads the config as a connection through [reach] would: a test's network brings its own clocks. It never dials.
    private val probe = transportTo(Origin.Http("localhost"), ClientTls.Plaintext, Http1Alpn)

    override val clock: Clock get() = probe.clock

    // Of the same clocks as [clock]: a simulated network has both.
    override val calendar: Calendar get() = Calendar.Is(clocks().wall)

    private fun clocks(): Clocks =
        when (reach) {
            Reach.Os -> config.clocks
            is Reach.Through ->
                when (val time = reach.network.time()) {
                    NetworkTime.Process -> config.clocks
                    is NetworkTime.Simulated -> time.clocks
                }
        }

    override val memory: BufferFactory get() = config.bufferFactory

    override fun watch(): Watch = probe.watch()

    override fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher = if (probe is Pumped) probe.pumpedOn(own) else own

    override fun learns(origin: Origin): Learns =
        when (origin) {
            is Origin.Http -> Learns.ByAssumption
            is Origin.Https -> Learns.ByHandshake { offer -> picked(origin, offer) }
        }

    override fun known(
        origin: Origin,
        offer: ApplicationProtocol,
    ): Transport =
        when (origin) {
            is Origin.Http -> transportTo(origin, ClientTls.Plaintext, offer)
            is Origin.Https -> transportTo(origin, tls.overTcp(origin).withApplicationProtocols(offer), offer)
        }

    private fun transportTo(
        origin: Origin,
        tls: ClientTls,
        speaks: ApplicationProtocol,
    ): Transport = TcpConnection.transport(origin.dial, if (speaks == Http1Alpn) http11 else config, tls, TcpOptions.Default, reach)

    private suspend fun picked(
        origin: Origin.Https,
        offer: List<ApplicationProtocol>,
    ): Picked =
        TcpConnection
            .dialAhead(origin.dial, config, tls.overTcp(origin).withApplicationProtocols(offer), TcpOptions.Default, reach)
            .fold({
                if (agreed(it) ==
                    Http2Alpn
                ) {
                    Picked.Http2(it.transport, it)
                } else {
                    Picked.Http11(it.transportHolding(http11Holds), it)
                }
            }, { Picked.Failed(it) })

    private fun agreed(dialled: DialledAhead): ApplicationProtocol {
        val tls = dialled.tls
        val answer = if (tls is Tls.Negotiated) tls.alpn else ProtocolNegotiation.NotOffered
        // A server that picked nothing speaks what HTTP over TLS spoke before ALPN (RFC 9113 section 3.2).
        return if (answer is ProtocolNegotiation.Agreed) answer.protocol else Http1Alpn
    }
}
