@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.StreamFrames
import com.ditchoom.http.h3.fieldsOfSection
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.toQpack
import com.ditchoom.http.h3.tunnel.CAPSULE_PROTOCOL
import com.ditchoom.http.h3.tunnel.CAPSULE_PROTOCOL_ON
import com.ditchoom.http.h3.tunnel.CONNECT_UDP
import com.ditchoom.http.h3.tunnel.CONNECT_UDP_BIND
import com.ditchoom.http.h3.tunnel.ContentField
import com.ditchoom.http.h3.tunnel.TunnelCore
import com.ditchoom.http.h3.tunnel.TunnelEntry
import com.ditchoom.http.h3.tunnel.TunnelOver
import com.ditchoom.http.h3.tunnel.UdpTunnelClosed
import com.ditchoom.http.h3.tunnel.UdpTunnelNotOpened
import com.ditchoom.http.h3.tunnel.UdpTunnels
import com.ditchoom.http.h3.tunnel.tellTunnel
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.PeerDatagramRoom
import com.ditchoom.http.h3.webtransport.handOverBoth
import com.ditchoom.http.h3.webtransport.peerDatagramRoom
import com.ditchoom.io.Begins
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext

/** A client's UDP tunnels on one connection (RFC 9298): asks for each and runs it in [scope], the connection's. */
internal class UdpTunnelClient(
    private val connection: Http3Connection,
    private val tunnels: UdpTunnels,
    private val scope: CoroutineScope,
) {
    private val link get() = connection.link

    suspend fun <T : Any> open(wish: TunnelWish<T>): Outcome<T, Failure> {
        val place =
            when (val entry = tunnels.enter(Int.MAX_VALUE)) {
                is TunnelEntry.Entered -> entry.place
                TunnelEntry.Full, TunnelEntry.Closing -> return notOpened(wish, UdpTunnelNotOpened.NotAsked.GoingAway)
            }
        var owner = PlaceOwner.TheAsk
        try {
            return when (val asked = ask(wish)) {
                is Asked.Refused -> notOpened(wish, asked.why)
                is Asked.Granted -> {
                    val at = asked.stream.streamId.id
                    val raw = asked.stream.handOverBoth()
                    link.watch.tellTunnel { wish.opened(Where.Stream(it, at), asked.made) }
                    owner = PlaceOwner.TheTunnel
                    scope.startOwed(
                        begins = Begins.Always,
                        work = { asked.core.run(raw) { connection.abortFor(it) } },
                    ) {
                        // The scope may have been over before the work began: the tunnel is over then too.
                        asked.core.settle(TunnelOver.Cancelled)
                        tunnels.leave(place)
                        tellClosed(asked.core)
                    }
                    place.core.complete(asked.core)
                    Outcome.ok(asked.made)
                }
            }
        } finally {
            if (owner == PlaceOwner.TheAsk) tunnels.leave(place)
        }
    }

    private fun tellClosed(core: TunnelCore) {
        val end = core.endNow()
        link.watch.tellTunnel { UdpTunnelClosed(Where.Stream(it, core.streamId.id), end, core.tally.counts()) }
    }

    private fun <T : Any> notOpened(
        wish: TunnelWish<T>,
        why: UdpTunnelNotOpened,
    ): Outcome<T, Failure> {
        link.watch.tellTunnel { wish.notOpened(it, why) }
        return Outcome.failed(why)
    }

    // Sends the request and reads its answer; nothing is sent to a proxy that cannot grant it.
    private suspend fun <T : Any> ask(wish: TunnelWish<T>): Asked<T> {
        if (wish.sense == TunnelWish.Sense.ZoneInTarget) return Asked.Refused(UdpTunnelNotOpened.NotAsked.ZoneInTarget)
        val settings =
            when (val seen = connection.awaitPeerSettings()) {
                is PeerSettingsSeen.Got -> seen.settings
                PeerSettingsSeen.DeadlinePassed -> return Asked.Refused(UdpTunnelNotOpened.NotAsked.SettingsTooLate)
                PeerSettingsSeen.ConnectionEnded -> return ended()
            }
        if (connection.goingAway) return Asked.Refused(UdpTunnelNotOpened.NotAsked.GoingAway)
        val carried =
            when (val room = link.peerDatagramRoom()) {
                is PeerDatagramRoom.Negotiated -> room.datagrams
                PeerDatagramRoom.NotNegotiated -> return Asked.Refused(UdpTunnelNotOpened.NotAsked.NoQuicDatagrams)
                is PeerDatagramRoom.ConnectionEnded -> return Asked.Refused(UdpTunnelNotOpened.ConnectionEnded(room.end))
            }
        if (settings.h3Datagram != PeerSwitch.On || settings.enableConnectProtocol != PeerSwitch.On) {
            return Asked.Refused(UdpTunnelNotOpened.NotAsked.ProxyLacksSupport)
        }
        val fields = requestFields(wish)
        connection.checkRequestSendable(fields)
        val stream =
            try {
                connection.openRequestStream()
            } catch (gone: Http3TransportException) {
                return endedBy(gone.failure)
            }
        return asked(wish, carried, stream, fields)
    }

    private suspend fun <T : Any> asked(
        wish: TunnelWish<T>,
        carried: LinkDatagrams.Negotiated,
        stream: H3Stream,
        fields: List<QpackHeaderField>,
    ): Asked<T> {
        connection.routeDatagrams()
        val begun = wish.begin(link, stream.streamId, carried)
        val core = begun.core
        // Before the request goes out: a datagram the proxy sends with its answer is already routed, and may overtake it.
        core.begin()
        val reader = Http3StreamReader(stream, StreamFrames.Message)
        var granted = Grant.No
        try {
            connection.writeRequestHead(stream, fields)
            val head = connection.readConnectHead(stream, reader, wish.answerWait)
            return when (val answer = answerIn(head)) {
                is Answer.No -> {
                    stream.resetQuietly(Http3ErrorCode.NO_ERROR, ResetWhy.ConnectNotEstablished)
                    Asked.Refused(answer.why)
                }
                Answer.Yes ->
                    when (val got = begun.granted(Status(head.status), head.headers)) {
                        is TunnelWish.Got.All -> {
                            granted = Grant.Yes
                            Asked.Granted(stream, core, got.made)
                        }
                        is TunnelWish.Got.NotIt -> {
                            stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.ConnectNotEstablished)
                            Asked.Refused(got.why)
                        }
                    }
            }
        } catch (violated: Http3StreamException) {
            connection.reactToConnectError(stream, violated)
            return Asked.Refused(
                when (val violation = violated.violation) {
                    is Http3Violation.StreamResetByPeer -> UdpTunnelNotOpened.NotGranted.Reset(violation.resetCode)
                    else -> UdpTunnelNotOpened.NotGranted.Malformed(violation)
                },
            )
        } catch (gone: Http3TransportException) {
            return when (val failure = gone.failure) {
                is Http3TransportFailure.Gone.PeerStopped -> Asked.Refused(UdpTunnelNotOpened.NotGranted.Reset(failure.code.value))
                is Http3TransportFailure.NotNow.ReadDeadlinePassed -> tooLate(stream, wish)
                else -> endedBy(failure)
            }
        } catch (_: TimeoutCancellationException) {
            return tooLate(stream, wish)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled) }
            throw cancelled
        } finally {
            reader.release()
            if (granted == Grant.No) core.settle(TunnelOver.Cancelled)
        }
    }

    private suspend fun tooLate(
        stream: H3Stream,
        wish: TunnelWish<*>,
    ): Asked<Nothing> {
        stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.PeerStalled(wish.answerWait.toDuration()))
        return Asked.Refused(UdpTunnelNotOpened.NotGranted.AnswerTooLate)
    }

    /** Whether [head] grants the tunnel (RFC 9298 section 3.5). */
    private fun answerIn(head: ConnectHead): Answer {
        val status = Status(head.status)
        if (head.status !in 200..299) {
            return Answer.No(UdpTunnelNotOpened.NotGranted.Refused(status, fieldsOfSection(BufferFactory.managed(), head.headers)))
        }
        val content = ContentField.of(head.headers.asSequence().map { it.name })
        if (content == ContentField.None && head.status !in 204..206) return Answer.Yes
        return Answer.No(UdpTunnelNotOpened.NotGranted.WithContent(status, content))
    }

    private suspend fun ended(): Asked<Nothing> = Asked.Refused(UdpTunnelNotOpened.ConnectionEnded(link.awaitEnd()))

    private suspend fun endedBy(failure: Http3TransportFailure): Asked<Nothing> =
        when (failure) {
            is Http3TransportFailure.Gone.ConnectionEnded -> Asked.Refused(UdpTunnelNotOpened.ConnectionEnded(failure.end))
            else -> ended()
        }

    private fun requestFields(wish: TunnelWish<*>): List<QpackHeaderField> =
        buildList {
            add(QpackHeaderField(":method", "CONNECT"))
            add(QpackHeaderField(":protocol", CONNECT_UDP))
            add(QpackHeaderField(":scheme", "https"))
            add(QpackHeaderField(":authority", wish.proxy.authority.text))
            add(QpackHeaderField(":path", wish.path))
            add(QpackHeaderField(CAPSULE_PROTOCOL, CAPSULE_PROTOCOL_ON))
            addAll(wish.own)
            // `:authority` is the host (RFC 9114 section 4.3.1), and what kind of tunnel it is, is this request's own to say.
            addAll(wish.fields.toQpack().filterNot { field -> OURS.any { field.name.equals(it, ignoreCase = true) } })
        }

    /** Who gives a tunnel's place back. */
    private enum class PlaceOwner { TheAsk, TheTunnel }

    private enum class Grant { No, Yes }

    private sealed interface Asked<out T : Any> {
        class Granted<T : Any>(
            val stream: H3Stream,
            val core: TunnelCore,
            val made: T,
        ) : Asked<T>

        class Refused(
            val why: UdpTunnelNotOpened,
        ) : Asked<Nothing>
    }

    private sealed interface Answer {
        data object Yes : Answer

        class No(
            val why: UdpTunnelNotOpened,
        ) : Answer
    }

    private companion object {
        /** The fields the app's own do not replace. */
        val OURS = listOf("host", CAPSULE_PROTOCOL, CONNECT_UDP_BIND)
    }
}
