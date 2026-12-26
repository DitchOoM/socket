package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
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
    val network: NetworkWatch,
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
)
