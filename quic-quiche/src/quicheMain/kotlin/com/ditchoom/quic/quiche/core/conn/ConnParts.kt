package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.path.NetworkWatch
import com.ditchoom.quic.quiche.core.path.PathCommand
import com.ditchoom.quic.quiche.core.path.PathHome
import com.ditchoom.quic.quiche.core.path.PathStage
import com.ditchoom.quic.quiche.core.sched.SendLedger
import com.ditchoom.quic.quiche.core.stream.StreamTable

/** The components of one connection, each held here and nowhere else. An immutable record; [Turn] orders them. */
internal class ConnParts(
    val role: QuicRole,
    val life: ConnLife,
    val handshake: Handshake,
    val streams: StreamTable,
    val timer: ConnTimer,
    val ingress: Ingress,
    val egress: Egress,
    val release: Release,
    val flight: ConnFlight,
    val inbox: WorkInbox<ConnWork, ConnEnd>,
    val slots: ConnSlots,
    val sink: ConnSink,
    val ackReads: AckHoldReads,
    val sends: SendLedger,
    /** What a handshake whose sends were all refused says about the app's access to its peer. */
    val access: SendsAccess,
    val endHold: EndHold,
    /** Whether the peer may send, for whoever waits for it. */
    val room: ReceiveRoom,
) : PathHome {
    override val stage: PathStage
        get() =
            when (life.view()) {
                is Life.Running ->
                    when (handshake.confirmation()) {
                        Confirmation.Pending -> PathStage.Unconfirmed
                        Confirmation.Confirmed -> PathStage.Confirmed
                    }
                is Life.Closing, is Life.Over -> PathStage.Closing
            }

    override val dataHanded: Long get() = streams.io.output + slots.datagrams.sent()

    override val writesWaiting: Int get() = streams.reads.writesWaiting

    override val pings: Long get() = slots.keepAlive.pinged()

    override val readsWaiting: Int get() = streams.reads.waiting

    override val handedUp: Long get() = streams.handedUp

    override fun run(
        now: Nanos,
        command: PathCommand.OfConnection,
    ) = does(now, command)
}

/** Monotonic: the datagrams quiche took to send. */
private fun Datagrams.sent(): Long =
    when (this) {
        is Datagrams.Off -> 0L
        is Datagrams.On -> out.output
    }

/** What the connection knows of its network: its paths' own. */
internal val ConnParts.network: NetworkWatch
    get() =
        when (val paths = slots.paths) {
            is Paths.Client -> paths.paths.machine.network
            is Paths.Server -> paths.network
        }
