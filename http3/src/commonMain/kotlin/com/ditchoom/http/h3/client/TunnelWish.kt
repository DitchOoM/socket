@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.tunnel.CONNECT_UDP_BIND
import com.ditchoom.http.h3.tunnel.CONNECT_UDP_BIND_ON
import com.ditchoom.http.h3.tunnel.PublicAddresses
import com.ditchoom.http.h3.tunnel.RelayInbox
import com.ditchoom.http.h3.tunnel.TunnelCore
import com.ditchoom.http.h3.tunnel.TunnelInbox
import com.ditchoom.http.h3.tunnel.UdpProxyTemplate
import com.ditchoom.http.h3.tunnel.UdpRelayChannel
import com.ditchoom.http.h3.tunnel.UdpRelayNotGranted
import com.ditchoom.http.h3.tunnel.UdpRelayOpened
import com.ditchoom.http.h3.tunnel.UdpRelayRequest
import com.ditchoom.http.h3.tunnel.UdpTunnel
import com.ditchoom.http.h3.tunnel.UdpTunnelCore
import com.ditchoom.http.h3.tunnel.UdpTunnelNotGranted
import com.ditchoom.http.h3.tunnel.UdpTunnelNotOpened
import com.ditchoom.http.h3.tunnel.UdpTunnelOpened
import com.ditchoom.http.h3.tunnel.UdpTunnelRequest
import com.ditchoom.http.h3.tunnel.hasZone
import com.ditchoom.http.h3.tunnel.publicAddressesIn
import com.ditchoom.http.h3.tunnel.saysBind
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Where

/** What a client asks a proxy for with a `connect-udp` request: a tunnel to a target, or an address at the proxy; [T] is what it gets. */
internal sealed class TunnelWish<T : Any>(
    val proxy: UdpProxyTemplate,
    val fields: Fields,
    val answerWait: Deadline,
) {
    /** Whether a proxy could make anything of it. */
    abstract val sense: Sense

    /** The request's path. */
    abstract val path: String

    /** The request's fields only this kind has. */
    abstract val own: List<QpackHeaderField>

    /** What the tunnel is at this end, made before the request goes out. */
    abstract fun begin(
        link: QuicLink,
        stream: QuicStreamId,
        carried: LinkDatagrams.Negotiated,
    ): Begun<T>

    abstract fun opened(
        at: Where.Stream,
        made: T,
    ): Fact

    abstract fun notOpened(
        at: Where.Link,
        why: UdpTunnelNotOpened,
    ): Fact

    enum class Sense { Fine, ZoneInTarget }

    /** A tunnel whose request is on its way; [granted] is what the app gets of a 2xx with these fields. */
    class Begun<T : Any>(
        val core: TunnelCore,
        val granted: (Status, List<QpackHeaderField>) -> Got<T>,
    )

    sealed interface Got<out T : Any> {
        class All<T : Any>(
            val made: T,
        ) : Got<T>

        /** The answer granted something else. */
        class NotIt(
            val why: UdpTunnelNotOpened.NotGranted,
        ) : Got<Nothing>
    }
}

/** [request]: a tunnel to its target (RFC 9298 section 3). */
internal class TunnelToTarget(
    private val request: UdpTunnelRequest,
) : TunnelWish<UdpTunnel>(request.proxy, request.fields, request.answerWait) {
    override val sense: Sense get() = if (request.target.host.hasZone()) Sense.ZoneInTarget else Sense.Fine
    override val path: String get() = proxy.path.expand(request.target)
    override val own: List<QpackHeaderField> get() = emptyList()

    override fun begin(
        link: QuicLink,
        stream: QuicStreamId,
        carried: LinkDatagrams.Negotiated,
    ): Begun<UdpTunnel> {
        val inbox = TunnelInbox(request.target, request.queue, link.bufferFactory)
        val core = UdpTunnelCore(link, stream, carried, inbox)
        return Begun(core) { _, _ -> Got.All(UdpTunnel(core, inbox, request.target, link.clock)) }
    }

    override fun opened(
        at: Where.Stream,
        made: UdpTunnel,
    ): Fact = UdpTunnelOpened(at, H3Role.Client, request.target)

    override fun notOpened(
        at: Where.Link,
        why: UdpTunnelNotOpened,
    ): Fact = UdpTunnelNotGranted(at, request.target, why)
}

/** [request]: an address at the proxy (draft-ietf-masque-connect-udp-listen-16 section 2). It names no target, so no proxy takes it for a tunnel. */
internal class AddressAtProxy(
    private val request: UdpRelayRequest,
) : TunnelWish<UdpRelayChannel>(request.proxy, request.fields, request.answerWait) {
    override val sense: Sense get() = Sense.Fine
    override val path: String get() = proxy.path.expandForAnyone()
    override val own: List<QpackHeaderField> get() = listOf(QpackHeaderField(CONNECT_UDP_BIND, CONNECT_UDP_BIND_ON))

    override fun begin(
        link: QuicLink,
        stream: QuicStreamId,
        carried: LinkDatagrams.Negotiated,
    ): Begun<UdpRelayChannel> {
        val inbox = RelayInbox(stream.id / 4, request.queue, link.bufferFactory)
        val core = TunnelCore(link, stream, carried, inbox)
        return Begun(core) { status, fields ->
            val at = publicAddressesIn(fields)
            if (saysBind(fields) && at is PublicAddresses.Given) {
                inbox.begin()
                Got.All(UdpRelayChannel(core, inbox, at.first, at.others, link.clock))
            } else {
                Got.NotIt(UdpTunnelNotOpened.NotGranted.WithoutAddress(status))
            }
        }
    }

    override fun opened(
        at: Where.Stream,
        made: UdpRelayChannel,
    ): Fact = UdpRelayOpened(at, H3Role.Client, made.localAddress)

    override fun notOpened(
        at: Where.Link,
        why: UdpTunnelNotOpened,
    ): Fact = UdpRelayNotGranted(at, why)
}
