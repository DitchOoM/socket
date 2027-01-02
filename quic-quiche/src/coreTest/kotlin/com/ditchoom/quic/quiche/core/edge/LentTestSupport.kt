@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.udp.IoDrops
import com.ditchoom.quic.quiche.core.udp.LentDrop
import com.ditchoom.quic.quiche.link.QuicClaim
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.udp.SharedPort
import com.ditchoom.udp.Unclaimed
import com.ditchoom.udp.share
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

internal const val LENT_LOOPBACK = "127.0.0.1"
internal val LENT_WAIT = 10.seconds

/** A lent client on [channel], connected to [port] on loopback, on [loops]. */
internal suspend fun lentClient(
    channel: AnyPeerDatagramChannel,
    port: Int,
    loops: Loops = Loops.Shared,
    host: String = LENT_LOOPBACK,
): CoreClient =
    coreConnect(
        host = Host(host),
        port = port,
        identity = Host("localhost"),
        options = coreTestOptions.withSessionStore(QuicSessionStore.NotKept),
        factory = leakedMemory(),
        api = platformQuicheApi(),
        deadline = ConnectDeadline.after(LENT_WAIT, realClock.clocks),
        readPolicy = Deadline.Within(LENT_WAIT),
        writePolicy = Deadline.Within(LENT_WAIT),
        loops = loops,
        ride = ClientRide.Lent(lentChannelOf(channel)),
    )

/** A listener on [channel] (lent) whose connections echo every stream, and the job running its handlers. */
internal suspend fun CoroutineScope.echoingListener(
    channel: AnyPeerDatagramChannel,
): Pair<QuicListener<QuicConnection>, kotlinx.coroutines.Job> {
    val listener =
        assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
            serveQuicOnCore(channel, platformTlsConfig(), coreTestOptions.forServer(), memory = leakedMemory()),
        ).value
    return listener to launch { listener.serve { acceptEachStream(::sharedPortEcho) } }
}

/** A listener on its own loopback socket whose connections echo every stream, and the job running its handlers. */
internal suspend fun CoroutineScope.echoingOwnedListener(): Pair<QuicListener<QuicConnection>, kotlinx.coroutines.Job> {
    val served =
        serveQuicOnCore(
            BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
            platformTlsConfig(),
            coreTestOptions.forServer(),
            memory = leakedMemory(),
        )
    val listener = assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(served).value
    return listener to launch { listener.serve { acceptEachStream(::sharedPortEcho) } }
}

/** What [client]'s lent io dropped for [why]. */
internal fun CoreClient.lentDrops(why: LentDrop): Long = assertIs<IoDrops.Lent>(socket.io).drops.count(why)

/** Whether a connect or serve could claim [channel] now; a claim made to find out is given back at once. */
internal fun claimable(channel: AnyPeerDatagramChannel): Boolean =
    when (val claimed = LentChannels.claim(channel)) {
        is Claimed.Lent -> true.also { claimed.channel.claim.entryFailed() }
        is Claimed.InUse -> false
    }

/** A UDP port a test shares with QUIC alone: [quic] is QUIC's handle from `share { claim(QuicClaim) }`, and [close] ends the port. */
internal class SharedQuic(
    val quic: AnyPeerDatagramChannel,
    private val port: SharedPort<*>,
) {
    /** The bound local endpoint the handle shares. */
    val localAddress: SocketAddress get() = port.localAddress

    /** Closes the socket and ends the handle. */
    fun close() = port.close()
}

/** Shares this bound port with QUIC alone, its reader on [scope]. */
internal fun AnyPeerDatagramChannel.shareQuic(scope: CoroutineScope): SharedQuic {
    val shared =
        share(scope) {
            val quic = claim(QuicClaim)
            unclaimed(Unclaimed.Drop)
            quic
        }.getOrElse { throw AssertionError("the QUIC claim was refused: $it") }
    return SharedQuic(shared.handles, shared)
}
