package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.readText
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.HandshakeMilestone
import com.ditchoom.quic.HandshakeStepTaken
import com.ditchoom.quic.HandshakeWait
import com.ditchoom.quic.PeerMigration
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.LeafCert
import com.ditchoom.quic.quiche.PtoCeiling
import com.ditchoom.quic.quiche.asPeerMigration
import com.ditchoom.quic.quiche.connPeerMigrationPermission
import com.ditchoom.quic.quiche.core.life.HandshakeProgress
import com.ditchoom.quic.quiche.core.life.HandshakeReached
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.RttSample
import com.ditchoom.quic.quiche.core.observe.ConnFacts
import com.ditchoom.quic.quiche.core.observe.info
import com.ditchoom.quic.quiche.core.observe.warning
import com.ditchoom.quic.quiche.core.path.PathRead
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.time.Duration.Companion.nanoseconds

internal enum class HandshakeStep { Handshaking, JustEstablished, Established, DeadlinePassed }

/** Whether the handshake still waits for its confirmation. */
internal enum class Confirmation { Pending, Confirmed }

/** How far the handshake got: still running, or completed (confirmed or not). */
internal enum class Progress { Handshaking, Established }

/** Whether the caller is still to be told the handshake completed: once, at the end of the serve that completed it. */
internal enum class Announcement { Due, None }

private enum class Told { Not, Due, Done }

private sealed interface Phase {
    /** Not confirmed: how far it got. */
    class Pending : Phase {
        var progress = Progress.Handshaking
    }

    data object Confirmed : Phase

    /** The deadline passed with the handshake incomplete: the connection is closing, and the deadline offers no wake. */
    data object TimedOut : Phase
}

private sealed interface Deadline {
    data object None : Deadline

    class At(
        val dueNanos: Long,
    ) : Deadline
}

/**
 * The handshake's phase, its PTO ceiling, its deadline and the report of its end. An adaptive rule gives quiche its
 * ceiling once: from the rule's first, 3× with each PTO expiry, back to the first when a packet number space's keys are
 * discarded, and released at the first RTT sample in the application space after confirmation; quiche alone holds that
 * state. The deadline ends the connection only while the handshake is incomplete: once it completes the caller holds
 * the connection, and the idle timeout owns a confirmation that is late.
 */
@Confined
internal class Handshake(
    private val q: QuicheConnRef,
    private val rule: HandshakeRule,
    private val startedNanos: Long,
    private val alpn: NativeBytes,
    private val chain: ChainSource,
    /** The memory the peer's leaf certificate is read into, to be hashed. */
    private val factory: BufferFactory,
    /** What the handshake tells its observer: each milestone once. */
    private val facts: ConnFacts = ConnFacts.Off,
) {
    private val pending = Phase.Pending()
    private var phase: Phase = pending

    private var told = Told.Not

    /** Whether the handshake completed and was reported, with what it settled. */
    private var fate: HandshakeFate = HandshakeFate.NotCompleted

    /** quiche's PTO expiries seen while unconfirmed. */
    private var expiries = 0L
    private val deadline: Deadline =
        when (val bound = rule.bound) {
            is HandshakeBound.UntilClosed -> Deadline.None
            // Held at the clock's latest time rather than wrapping: a bound beyond the clock's range never falls due.
            is HandshakeBound.Bounded -> Deadline.At((Nanos(startedNanos) + bound.nanos).value)
        }

    init {
        when (val pto = rule.pto) {
            is PtoRule.Rfc9002 -> Unit
            is PtoRule.Adaptive ->
                q.api.connSetHandshakePtoCeiling(q.handle, PtoCeiling.Growing(pto.firstCeilingNanos, GROWTH.toInt(), MAX_CEILING_NANOS))
        }
    }

    /** [HandshakeFate.Completed] once the completion was reported, which is before any end. */
    fun fate(): HandshakeFate = fate

    /** The completion was reported with [facts], the peer's chain delivered with them. */
    fun reported(facts: HandshakeFacts) {
        fate = HandshakeFate.Completed(facts)
    }

    fun confirmation(): Confirmation =
        when (phase) {
            is Phase.Pending, is Phase.TimedOut -> Confirmation.Pending
            is Phase.Confirmed -> Confirmation.Confirmed
        }

    /** How far the handshake got as of the last [step]. */
    fun reached(): Progress =
        when (phase) {
            is Phase.Pending, is Phase.TimedOut -> pending.progress
            is Phase.Confirmed -> Progress.Established
        }

    fun step(now: Nanos): HandshakeStep {
        when (phase) {
            is Phase.Confirmed -> return HandshakeStep.Established
            is Phase.TimedOut -> return HandshakeStep.DeadlinePassed
            is Phase.Pending -> Unit
        }
        val was = pending.progress
        noticeCompletion()
        val reached = pending.progress
        val just = if (was == Progress.Handshaking) HandshakeStep.JustEstablished else HandshakeStep.Established
        if (reached == Progress.Established && q.api.connIsHandshakeConfirmed(q.handle)) {
            phase = Phase.Confirmed
            facts.info { HandshakeStepTaken(it, HandshakeMilestone.Confirmed, HandshakeWait.Nothing) }
            return just
        }
        if (reached == Progress.Handshaking && passed(now)) {
            phase = Phase.TimedOut
            facts.warning { HandshakeStepTaken(it, HandshakeMilestone.DeadlinePassed, HandshakeWait.PeerFlight) }
            return HandshakeStep.DeadlinePassed
        }
        return when (reached) {
            Progress.Handshaking -> HandshakeStep.Handshaking
            Progress.Established -> just
        }
    }

    /**
     * Notes that quiche completed the handshake, once, whoever asks first: a [step] of the serve, or the end of a connection
     * whose serve never reached its step (the end came with the work before it, or with a datagram that failed). The
     * completion is then still due to be announced, so no end can leave a completed handshake unannounced.
     */
    fun noticeCompletion() {
        when (phase) {
            is Phase.Confirmed, is Phase.TimedOut -> return
            is Phase.Pending -> Unit
        }
        if (pending.progress == Progress.Handshaking && q.api.connIsEstablished(q.handle)) {
            pending.progress = Progress.Established
            told = Told.Due
            facts.info { HandshakeStepTaken(it, HandshakeMilestone.Established, HandshakeWait.PeerConfirmation) }
        }
    }

    /** [Announcement.Due] once, the first time it is asked after [step] answered [HandshakeStep.JustEstablished]. */
    fun announcement(): Announcement =
        when (told) {
            Told.Due -> {
                told = Told.Done
                Announcement.Due
            }
            Told.Not, Told.Done -> Announcement.None
        }

    /** quiche's timeout ran while the handshake is unconfirmed: its PTO expiries in [read] are counted for the report. */
    fun expired(read: PathRead) {
        when (read) {
            is PathRead.Unread -> Unit
            is PathRead.Read -> expiries = maxOf(expiries, read.probes)
        }
    }

    /** Offers the deadline while the handshake is incomplete; offers nothing otherwise. */
    fun offerWake(sink: WakeSink) {
        when (pending.progress) {
            Progress.Established -> return
            Progress.Handshaking -> Unit
        }
        when (phase) {
            is Phase.Confirmed, is Phase.TimedOut -> return
            is Phase.Pending -> Unit
        }
        when (val d = deadline) {
            is Deadline.None -> Unit
            is Deadline.At -> sink.offer(Nanos(d.dueNanos))
        }
    }

    /** The negotiated ALPN, copied into its scratch; its length. */
    fun alpn(): Int = q.api.connApplicationProto(q.handle, alpn.address, alpn.capacity)

    /**
     * Once, after [step] answered [HandshakeStep.JustEstablished], with quiche alive: what the handshake settled is copied
     * out of quiche ([HandshakeFacts], and the peer's chain as [chain] says), for the report. The fate stays
     * [HandshakeFate.NotCompleted] until the report was delivered ([reported]).
     */
    fun report(
        now: Nanos,
        read: PathRead,
        resumption: QuicResumptionOutcome,
        datagrams: Datagrams,
    ): ConnectReport {
        val sample = sampleOf(read)
        val probes = probesOf(read)
        val took = now.value - startedNanos
        val peerChain = peerChainOf(chain, q, alpn)
        val went = HandshakeWent(sample, rule.priorNanos().nanoseconds, rule.link, probes)
        val facts =
            HandshakeFacts(alpnText(), resumption, peerLeafOf(peerChain, q, alpn, factory), peerDatagrams(datagrams), peerMoves(), went)
        return ConnectReport(
            handshakeNanos = took,
            facts = facts,
            chain = peerChain,
            firstSample = sample,
            priorNanos = rule.priorNanos(),
            link = rule.link,
            probes = probes,
            pace = paceOf(sample, probes, took),
        )
    }

    /** Whether the connection's datagrams are negotiated: [datagrams] is this end's side, the peer's `max_datagram_frame_size` is read from quiche. */
    fun peerDatagrams(datagrams: Datagrams): Negotiation = datagrams.negotiation(q.api.connPeerTransportParams(q.handle))

    /** What the peer's transport parameters say of moving: whether it sent `disable_active_migration`. */
    fun peerMoves(): PeerMigration = q.api.connPeerMigrationPermission(q.handle).asPeerMigration()

    /** At a server's accepted 0-RTT: a copy of the client's leaf, which the resumed session carries, read as [report] reads it. */
    fun earlyLeaf(): LeafCert = peerLeafOf(PeerChain.NotCopied, q, alpn, factory)

    /** The negotiated ALPN as text: quiche's once the server's EncryptedExtensions were read. */
    fun negotiated(): ApplicationProtocol = alpnText()

    private fun alpnText(): ApplicationProtocol {
        val length = alpn()
        val text = alpn.owner
        text.position(0)
        text.setLimit(length)
        return ApplicationProtocol(text.readText(length))
    }

    /** Once, after [step] answered [HandshakeStep.DeadlinePassed], so the handshake never completed: what the peer answered. */
    fun progress(
        now: Nanos,
        read: PathRead,
    ): HandshakeProgress =
        HandshakeProgress(
            waited = (now.value - startedNanos).nanoseconds,
            firstSample = sampleOf(read),
            prior = rule.priorNanos().nanoseconds,
            link = rule.link,
            probes = probesOf(read),
            reached =
                when (read) {
                    is PathRead.Unread -> HandshakeReached.NothingReceived
                    is PathRead.Read -> if (read.received > 0) HandshakeReached.PeerAnswered else HandshakeReached.NothingReceived
                },
        )

    private fun passed(now: Nanos): Boolean =
        when (val d = deadline) {
            is Deadline.None -> false
            is Deadline.At -> now.value >= d.dueNanos
        }

    private fun sampleOf(read: PathRead): RttSample =
        when (read) {
            is PathRead.Unread -> RttSample.None
            is PathRead.Read -> read.rtt
        }

    private fun probesOf(read: PathRead): Int =
        when (read) {
            is PathRead.Unread -> expiries.toInt()
            is PathRead.Read -> maxOf(read.probes, expiries).toInt()
        }

    private fun paceOf(
        sample: RttSample,
        probes: Int,
        tookNanos: Long,
    ): ConnectPace =
        when (sample) {
            is RttSample.None -> if (probes > 0) ConnectPace.Slow(SlowConnect.ProbesNeeded) else ConnectPace.AsExpected
            is RttSample.Sampled -> {
                val rtt = sample.rtt.inWholeNanoseconds
                when {
                    rtt > GROWTH * rule.priorNanos() -> ConnectPace.Slow(SlowConnect.RttAbovePrior)
                    probes > 0 -> ConnectPace.Slow(SlowConnect.ProbesNeeded)
                    tookNanos > GROWTH * rtt -> ConnectPace.Slow(SlowConnect.PeerSlowToAnswer)
                    else -> ConnectPace.AsExpected
                }
            }
        }

    private companion object {
        const val GROWTH = 3L

        /** An hour: a ceiling past every idle timeout, where growing it further changes nothing. */
        const val MAX_CEILING_NANOS = 3_600_000_000_000L
    }
}
