@file:OptIn(ExperimentalSansIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Foreign
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import kotlin.time.Duration

// What a QUIC connection and a QUIC server tell of the handshake, of closing, and of what a server refuses. A peer's close
// reason is Foreign: its text prints where everything is shown and its size elsewhere. Connection ids, tokens and keys never
// appear in a fact.

/** Where a handshake got to. */
enum class HandshakeMilestone {
    /** The handshake completed: quiche has the keys, and the connection is handed to the app. */
    Established,

    /** The peer's HANDSHAKE_DONE came, or the server confirmed: the handshake is confirmed. */
    Confirmed,

    /** The handshake's own deadline passed before it completed. */
    DeadlinePassed,
}

/** What a handshake that is not over waits for. */
enum class HandshakeWait {
    /** The peer's next flight. */
    PeerFlight,

    /** The peer's confirmation (HANDSHAKE_DONE, RFC 9001 section 4.1.2). */
    PeerConfirmation,

    /** Nothing: the handshake is over. */
    Nothing,
}

/** The handshake reached [milestone], and waits for [waitingFor]. */
@ConsistentCopyVisibility
data class HandshakeStepTaken
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val milestone: HandshakeMilestone,
        val waitingFor: HandshakeWait,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = if (milestone == HandshakeMilestone.DeadlinePassed) Level.Warning else Level.Info

        override fun write(out: FactWriter) {
            out.put("milestone", Shown(milestone.name))
            out.put("waitingFor", Shown(waitingFor.name))
        }
    }

/** How the app asked the connection to close. */
enum class CloseHow { Graceful, Immediate }

/**
 * [by] asked the connection [at] to close with [error], [how], and what it waits for before it is over is [waits]: the peer's
 * acknowledgement of everything written, or the peer's own end, for a graceful one; nothing for an immediate one.
 */
@ConsistentCopyVisibility
data class CloseAsked
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val error: QuicError,
        val how: CloseHow,
        val by: CloseAsker,
        val waits: CloseWaits,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("error", Shown(error.describe()))
            out.put("how", Shown(how.name))
            out.put("by", Shown(by.name))
            out.put("waits", Shown(waits.name))
        }
    }

/** Which kind of CONNECTION_CLOSE the peer sent: a transport error (frame 0x1c) or an application's (0x1d). */
enum class PeerCloseKind { Transport, Application }

/** The peer closed the connection: a [kind] CONNECTION_CLOSE came in with [code] and [reason], the peer's own words. */
@ConsistentCopyVisibility
data class CloseReceived
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val kind: PeerCloseKind,
        val code: Long,
        val reason: Foreign,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = if (code == 0L) Level.Info else Level.Warning

        override fun write(out: FactWriter) {
            out.put("kind", Shown(kind.name))
            out.put("code", code)
            out.put("reason", reason)
        }
    }

/** The CONNECTION_CLOSE left the connection in [size] datagram bytes, for [path]. */
@ConsistentCopyVisibility
data class CloseDatagramSent
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val size: ByteCount,
        val path: PathLabel,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("size", size)
            out.put("path", Shown(path.toString()))
        }
    }

/** Why the CONNECTION_CLOSE of a connection could not be sent. */
enum class CloseNotSentWhy {
    /** quiche wrote it for a path no socket of ours holds. */
    NoSocketForPath,

    /** quiche wrote nothing: it held no close to send. */
    NothingWritten,

    /** A server whose handshake is not confirmed may send only three times what the peer's address sent it, and quiche wrote nothing (RFC 9000 section 8.1). */
    AmplificationLimit,

    /** quiche had already closed the connection with nothing left to write. */
    AlreadyClosed,
}

/** The CONNECTION_CLOSE the connection owed could not be sent, because [why]: the peer learns of the end by silence. */
@ConsistentCopyVisibility
data class CloseNotSent
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val why: CloseNotSentWhy,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) = out.put("why", Shown(why.name))
    }

/** How a close the app asked for went. */
enum class CloseWent {
    /** Everything accepted before the close was delivered. */
    Drained,

    /** The graceful close's limit passed first, and what was undelivered was abandoned. */
    LimitReached,

    /** It closed at once. */
    Immediate,

    /** The connection ended another way first. */
    EndedFirst,

    /** No close was asked. */
    NotAsked,
}

/**
 * The connection is over, [went] as the close asked of it went: [unreadBytes] in [unreadStreams] streams were still held
 * for reads that had not come, [unsentStreams] streams still had a write waiting, and [unreadMessages] DATAGRAM-frame
 * messages were not taken. What was unread stays readable for the reads after the end.
 */
@ConsistentCopyVisibility
data class ConnectionOver
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val went: CloseWent,
        val unreadBytes: ByteCount,
        val unreadStreams: Long,
        val unsentStreams: Long,
        val unreadMessages: Long,
    ) : Fact(),
        QuicObserved {
        override val level: Level
            get() = if (went == CloseWent.LimitReached || unsentStreams > 0) Level.Warning else Level.Info

        override fun write(out: FactWriter) {
            out.put("went", Shown(went.name))
            out.put("unreadBytes", unreadBytes)
            out.put("unreadStreams", unreadStreams)
            out.put("unsentStreams", unsentStreams)
            out.put("unreadMessages", unreadMessages)
        }
    }

/** Why a server did not accept the connection an Initial asked for. */
enum class AcceptRefusal {
    /**
     * quiche answered NULL: it could not build a connection from the Initial and the server's config. The known cause is
     * the local transport parameters not fitting quiche's encoding buffer (a Retry's connection ids, datagrams and a long idle
     * timeout together); the client's handshake then never gets a reply.
     */
    QuicheDeclined,

    /** The peer's address could not be encoded for quiche. */
    PeerAddressUnencodable,

    /** The address the Initial arrived on could not be encoded for quiche. */
    LocalAddressUnencodable,

    /** The memory for the connection could not be had. */
    NoMemory,

    /** The server is shutting down and takes no more. */
    ServerClosing,
}

/** The server [at] did not start a connection for an Initial that came [from]: [why]. */
@ConsistentCopyVisibility
data class AcceptRefused
    @InternalQuicApi
    constructor(
        override val at: Where.Server,
        val why: AcceptRefusal,
        val from: PathLabel,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Problem

        override fun write(out: FactWriter) {
            out.put("why", Shown(why.name))
            out.put("from", Shown(from.toString()))
        }
    }

/**
 * Reading the socket of the server [at] failed [failures] times in a row with an error of the system that has no name here: it is read
 * again after [pause]. Told once for each length the pause grows to. The server goes on: its connections, and what it sends, are not paused.
 */
@ConsistentCopyVisibility
data class ServerReceivePaused
    @InternalQuicApi
    constructor(
        override val at: Where.Server,
        val pause: Duration,
        val failures: Int,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("pause", Shown(pause.toString()))
            out.put("failures", Shown(failures.toString()))
        }
    }

/**
 * A connection of the server [at] ended before an accept took it and was let go with [unread] that it had received and nobody read: the ended ones
 * that wait held as much as they may ([QuicOptions.acceptQueue]).
 */
@ConsistentCopyVisibility
data class EndedConnectionLetGo
    @InternalQuicApi
    constructor(
        override val at: Where.Server,
        val unread: ByteCount,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("unread", Shown(unread.toString()))
        }
    }

/** What a server answered without a connection. */
enum class StatelessAnswer { Retry, VersionNegotiation, StatelessReset, ConnectionRefused }

/** The server [at] answered a datagram from [from] statelessly: [answer]. Nothing was kept for the peer. */
@ConsistentCopyVisibility
data class StatelessReplied
    @InternalQuicApi
    constructor(
        override val at: Where.Server,
        val answer: StatelessAnswer,
        val from: PathLabel,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("answer", Shown(answer.name))
            out.put("from", Shown(from.toString()))
        }
    }

/** Whether the server became busy with handshakes or stopped being so. */
enum class BusyChange { Began, Ended }

/**
 * The server [at] became busy with handshakes ([change] [BusyChange.Began]: a new Initial without a valid token is answered
 * with a Retry from now on) or stopped being busy ([BusyChange.Ended]); [load] is the handshakes begun and held at that moment.
 */
@ConsistentCopyVisibility
data class ServerBusy
    @InternalQuicApi
    constructor(
        override val at: Where.Server,
        val change: BusyChange,
        val load: Long,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = if (change == BusyChange.Began) Level.Warning else Level.Info

        override fun write(out: FactWriter) {
            out.put("change", Shown(change.name))
            out.put("load", Shown(load.toString()))
        }
    }

/** How an Initial's address was shown valid. */
enum class AddressProof { RetryToken, NewToken }

/** The server [at] took an Initial whose address was proved by [how]; no Retry round trip was needed past this. */
@ConsistentCopyVisibility
data class AddressProven
    @InternalQuicApi
    constructor(
        override val at: Where.Server,
        val how: AddressProof,
        val from: PathLabel,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("how", Shown(how.name))
            out.put("from", Shown(from.toString()))
        }
    }
