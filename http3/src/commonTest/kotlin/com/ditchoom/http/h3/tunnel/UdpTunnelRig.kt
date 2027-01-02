@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeSend
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.inCallersSteps
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3Told
import com.ditchoom.http.h3.server.UdpRelayOpener
import com.ditchoom.http.h3.server.UdpTargetOpener
import com.ditchoom.http.h3.varint
import com.ditchoom.http.h3.webtransport.WebTransportRouting
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.testConfig
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

/** A buffer of [bytes], as the wire brings them. */
internal fun wired(bytes: List<Int>): ReadBuffer {
    val buffer = FixtureBuffers.allocate(bytes.size.coerceAtLeast(1).bytes)
    for (b in bytes) buffer.writeByte(b.toByte())
    buffer.resetForRead()
    return buffer
}

/** The SETTINGS of an end that takes tunnels. */
internal val TUNNEL_SETTINGS =
    arrayOf(Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L), Http3Setting(Http3SettingId.H3_DATAGRAM, 1L))

internal val ENDED: QuicConnectionEnd = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError)

/** An HTTP datagram of stream [stream]: its Quarter Stream ID and [rest]. */
internal fun httpDatagram(
    stream: Long,
    rest: List<Int>,
): List<Int> = varint(stream / 4) + rest

/** The bytes the fakes recorded, unsigned. */
internal fun List<Byte>.unsigned(): List<Int> = map { it.toInt() and 0xFF }

/** One end of an HTTP/3 connection whose QUIC a test scripts: streams, datagrams and the end. */
internal class TunnelRig(
    val quic: FakeQuicConnection,
    val datagrams: FakeDatagrams,
    private val arriving: Channel<QuicIncomingStream>,
) {
    fun arrive(stream: QuicIncomingStream) {
        arriving.trySend(stream)
    }

    /** The connection ends: no more streams or datagrams. */
    fun end() {
        datagrams.endWith(ENDED)
        arriving.close()
    }
}

/** A client whose request streams are [streams], one peer each; the proxy said [settings]. */
internal suspend fun TestScope.tunnelClient(
    streams: List<OwnedStream>,
    datagrams: FakeDatagrams = FakeDatagrams(),
    settings: List<Http3Setting> = TUNNEL_SETTINGS.toList(),
    config: TransportConfig = testConfig(TransportConfig.Default.leaked()),
): Pair<TunnelRig, Http3Connection> {
    val arriving = Channel<QuicIncomingStream>(Channel.UNLIMITED)
    val outgoing = ArrayDeque<QuicSendStream>(listOf(2L, 6L, 10L).map { FakeSend(it, StalledStream(emptyList())) })
    val bidi = ArrayDeque(streams.mapIndexed { i, peer -> FakeStream(i * 4L, peer) })
    val quic = FakeQuicConnection(outgoing, arriving.receiveAsFlow(), ArrayDeque(bidi), datagrams = datagrams)
    val rig = TunnelRig(quic, datagrams, arriving)
    val client = Http3Connection.bootstrap(this, QuicLink(quic, config), config, WebTransportRouting.Off)
    rig.arrive(H3Wire.control(3, *settings.toTypedArray()))
    return rig to client
}

/** A proxy as [use] says, whose sockets [opener] makes; the client said [settings]. */
internal fun TestScope.tunnelServer(
    use: UdpProxyUse,
    opener: UdpTargetOpener,
    datagrams: FakeDatagrams = FakeDatagrams(),
    settings: List<Http3Setting> = TUNNEL_SETTINGS.toList(),
    config: TransportConfig = testConfig(TransportConfig.Default.leaked()),
    control: QuicSendStream = FakeSend(3, StalledStream(emptyList())),
    relayOpener: UdpRelayOpener = UdpRelayOpener.Udp,
): TunnelRig {
    val arriving = Channel<QuicIncomingStream>(Channel.UNLIMITED)
    val quic = FakeQuicConnection(ArrayDeque(listOf(control)), arriving.receiveAsFlow(), datagrams = datagrams)
    val rig = TunnelRig(quic, datagrams, arriving)
    launch {
        Http3ServerConnection(
            this,
            QuicLink(quic, config),
            config.inCallersSteps(),
            0.bytes,
            { respond(h3Head(Status(200))) },
            options = Http3Told(http3 = H3ServerSettings.Default.withUdpProxy(use)),
            opener = opener,
            relayOpener = relayOpener,
        ).serve()
    }
    if (settings.isNotEmpty()) rig.arrive(H3Wire.control(2, *settings.toTypedArray()))
    return rig
}

/** The CONNECT of a tunnel to [path], with [more] beside its own fields. */
internal fun connectUdp(
    path: String = "/.well-known/masque/udp/192.0.2.6/443/",
    vararg more: Pair<String, String>,
): List<Int> =
    H3Wire.headers(
        ":method" to "CONNECT",
        ":protocol" to "connect-udp",
        ":scheme" to "https",
        ":authority" to "proxy.test",
        ":path" to path,
        "capsule-protocol" to "?1",
        *more,
    )

/** A client's request stream [id] with [bytes] on it already. */
internal fun TunnelRig.request(
    bytes: List<Int>,
    id: Long = 0,
): ConnectStreamPeer {
    val peer = ConnectStreamPeer().apply { send(bytes) }
    arrive(peerStream(id, peer))
    return peer
}

/** Every octet the endpoint wrote on the stream. */
internal fun ConnectStreamPeer.wroteBytes(): List<Int> = did.filterIsInstance<EndpointDid.Wrote>().flatMap { it.bytes }

/** Whether the endpoint answered with a head of exactly [fields], and nothing behind it. */
internal fun ConnectStreamPeer.answered(vararg fields: Pair<String, String>): Boolean = wroteBytes() == H3Wire.headers(*fields)

/** The socket of a proxy to its target, scripted: [arrive] is a packet of the target's, [sent] what the proxy sent it. */
internal class ScriptedTarget(
    override val peer: SocketAddress = SocketAddress(IpAddress("192.0.2.6"), Port(443)),
    override val localAddress: LocalAddress = LocalAddress.of(SocketAddress(IpAddress("198.51.100.9"), Port(40_000))),
    /** What every send answers; [DatagramSend.Sent] records the payload. */
    var nextSend: DatagramSend = DatagramSend.Sent,
) : OnePeerDatagramChannel {
    private val inbox = Channel<ReadBuffer>(Channel.UNLIMITED)
    private val lender = DatagramLender()
    private var ending: End = LinkFailures.weClosed
    var closed = false
        private set
    val sent = mutableListOf<List<Int>>()

    /** Told each payload the proxy sent. */
    var onSend: (List<Int>) -> Unit = {}
    val options = mutableListOf<DatagramSendOptions>()

    override val capabilities: DatagramCapabilities = DatagramCapabilities { }
    override val delivery: DatagramDelivery = DatagramDelivery.Raw
    override val maxPayload: ByteCount = 65_507.bytes
    override val isOpen: Boolean get() = !closed

    fun arrive(bytes: List<Int>) {
        inbox.trySend(wired(bytes))
    }

    /** The socket is over, for [reason]. */
    fun dies(reason: End) {
        ending = reason
        inbox.close()
    }

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (nextSend === DatagramSend.Sent) {
            val bytes = H3Wire.ints(payload)
            sent += bytes
            this.options += options
            onSend(bytes)
        }
        return nextSend
    }

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        val next = inbox.receiveCatching()
        if (!next.isSuccess) return DatagramReceipt.Closed(ending)
        return lender.lend(next.getOrThrow(), peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
    }

    override fun close() {
        closed = true
        inbox.close()
    }
}

/** Opens [target] for every tunnel and remembers what was asked for; the scope owns it, as it does a real socket. */
internal class OpensTarget(
    val target: ScriptedTarget = ScriptedTarget(),
) : UdpTargetOpener {
    val asked = mutableListOf<Dial.HostPort>()

    override suspend fun open(
        scope: com.ditchoom.transport.ConnectionScope,
        target: Dial.HostPort,
        config: TransportConfig,
    ): Outcome<OnePeerDatagramChannel, Failure> {
        asked += target
        return Outcome.ok(this.target)
    }
}

internal val PROXY = UdpProxyTemplate.wellKnown(Authority("proxy.test"))

/** What a proxy answers a tunnel it grants with. */
internal val GRANTED: List<Int> = H3Wire.headers(":status" to "200", "capsule-protocol" to "?1")
