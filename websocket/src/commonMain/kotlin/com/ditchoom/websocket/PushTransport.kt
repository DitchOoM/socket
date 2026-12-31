@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.pool.runCountOf
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong

/**
 * A sans-io [com.ditchoom.sansio.Transport] over a platform WebSocket ([PushLink]): the platform is the link, so there is
 * no carrier and no framing here. Each inbound message is offered to the machine whole, ending in
 * `Mark.EndOfMessage`; each outbound `cut` ends one message, and under [WsBoundary.EachFlush] so does the end of a flush.
 * A unit of the machine never straddles two messages: bytes it leaves unread at a message's end end the link with
 * [End.Truncated].
 *
 * The platform pushes and cannot hold input, so past [Limits.maxHeldBytes] queued or kept, or a message past
 * [Limits.maxMessageBytes], the link ends with [End.Overrun]. [PushLink.bufferedAmount] is the send room: a body that
 * would take it past [Limits.maxQueuedSendBytes] is [Put.Full] and the lane looks again shortly.
 *
 * The session's machine finds [WsMessages] on this link: the kind of each inbound message and the kind of each send.
 */
internal class PushTransport(
    private val connector: PushConnector,
    private val request: WsRequest,
    private val codes: CodeDecoder,
    private val limits: Limits,
    /** What this link stages its sends and keeps its messages in. The caller chooses; there is no default. */
    override val memory: BufferFactory,
    /** The clock every wait of this link runs on; the page that makes the link passes the monotonic one, a test its scheduler's. */
    override val clock: Clock,
) : com.ditchoom.sansio.Transport {
    override suspend fun run(session: Driven): Failure {
        val events = Channel<Event>(Channel.UNLIMITED)
        val held = AtomicLong(0)
        val up =
            try {
                withTimeout(request.handshakeWithin) { connector.open(Arrivals(events, held, limits)) }
            } catch (_: TimeoutCancellationException) {
                return WsDialFailure.Unanswered
            }
        return when (up) {
            PushOpen.Refused -> WsDialFailure.Refused
            is PushOpen.Up -> PushLane(session, up.link, events, held, request, codes, limits, memory, clock).run()
        }
    }

    override fun toString(): String = "PushTransport($request)"
}

/** What the lane is told, in order. */
private sealed interface Event {
    /** One inbound message, offered whole. [total] bytes are counted held until the machine is done with them. */
    class Message(
        val kind: WsKind,
        val bytes: ReadBuffer,
        val total: Int,
    ) : Event {
        /** The buffer library's proof for this message's bytes, once the lane checked them; [Utf8Checked.Empty] for what is not checked text. */
        var proof: Utf8Checked = Utf8Checked.Empty

        /** Whether the lane has checked this message yet: it is checked once, before the machine's first look. */
        var checked: Boolean = false

        /** Bytes of this message the machine kept: held until each slice is released. */
        var kept: Int = 0
    }

    class Overran(
        val which: Limit,
        val bound: Long,
    ) : Event

    class Closed(
        val code: Int,
        val reason: String,
    ) : Event

    /** The lane has something to look at: a released credit. */
    object Wake : Event

    /** A time the lane asked to be woken at has come. */
    object Timer : Event
}

/** The platform's reports as lane events; the held-bytes bound is checked here, where the platform pushes. */
private class Arrivals(
    private val events: Channel<Event>,
    private val held: AtomicLong,
    private val limits: Limits,
) : PushListener {
    override fun message(
        kind: WsKind,
        bytes: ReadBuffer,
    ) {
        val n = bytes.remaining()
        if (n.bytes > limits.maxMessageBytes) {
            events.trySend(Event.Overran(Limit.MessageBytes, limits.maxMessageBytes.inWholeBytes))
        } else if (held.addAndFetch(n.toLong()) > limits.maxHeldBytes.inWholeBytes) {
            events.trySend(Event.Overran(Limit.HeldBytes, limits.maxHeldBytes.inWholeBytes))
        } else {
            events.trySend(Event.Message(kind, bytes, n))
        }
    }

    override fun closed(
        code: Int,
        reason: String,
    ) {
        events.trySend(Event.Closed(code, reason))
    }
}

/** The layer the session's machine finds the [WsMessages] capability on: it passes everything through. */
private class KindLayer(
    initial: WsKind,
    private val checksText: Boolean,
    override val wake: LaneWake,
) : Machine,
    WsMessages,
    WsTextProofs {
    lateinit var above: Machine

    override var receiving: WsKind = WsKind.Binary

    // The lane checks every text message before the machine sees it (RFC 6455 §8.1) unless the application tolerated InvalidUtf8.
    override val textCheck: WsTextCheck get() = if (checksText) WsTextCheck.Checked else WsTextCheck.Tolerated

    /** The proof for the message being offered, set by the lane before each offer. */
    override var textProof: Utf8Checked = Utf8Checked.Empty

    var sendKind: WsKind = initial
        private set
    var closeCode: Int = 1000
        private set
    var closeReason: String = ""
        private set

    var pauses = PushPause.No
        private set

    override fun pause() {
        pauses = PushPause.Reader
    }

    override fun resume() {
        pauses = PushPause.No
    }

    override fun sending(kind: WsKind) {
        sendKind = kind
    }

    override fun closeWith(
        code: SendableCloseCode,
        reason: CloseReason,
    ) {
        closeCode = code.raw
        closeReason = reason.text
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = above.onBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = above.onFlush(out, now)

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = above.onEnd(end, now)
}

/** The lane's life: open, our close sent, or over with its end. */
private sealed interface Phase {
    object Open : Phase

    object CloseSent : Phase

    class Over(
        val end: End,
    ) : Phase
}

/** The machine's answer to its input: offered, held until its next flush, or stopped for good. */
private enum class Input { Open, Held, Paused, Stopped }

/** Whether the machine paused for its reader: it takes no message until it resumes, at a flush. */
private enum class PushPause { No, Reader }

/** Our direction: writable, a close owed after this flush, or sent. */
private enum class Ours { Open, FinishOwed, Finished }

/** What the platform said last, once the messages before it were offered. */
private sealed interface Tail {
    object Open : Tail

    class Closed(
        val code: Int,
        val reason: String,
    ) : Tail

    class Overran(
        val which: Limit,
        val bound: Long,
    ) : Tail
}

/** The machine wrote after cutting `Mark.Finished`. A bug in the machine. */
internal class PushWroteAfterFinished : IllegalStateException()

/** The machine read outside the bytes it was offered. A bug in the machine. */
internal class PushReadPastOffered(
    val position: Int,
    val start: Int,
    val limit: Int,
) : IllegalStateException()

private class PushLane(
    session: Driven,
    private val link: PushLink,
    private val events: Channel<Event>,
    private val held: AtomicLong,
    private val request: WsRequest,
    private val codes: CodeDecoder,
    private val limits: Limits,
    private val memory: BufferFactory,
    private val clock: Clock,
) {
    private val wake = LaneWake { events.trySend(Event.Wake) }
    private val checksText = !request.peer.tolerance.allows(WsViolation.InvalidUtf8)
    private val layer = KindLayer(request.kind, checksText, wake)
    private val textChecker = PieceChecker()
    private val pending = ArrayDeque<Event.Message>()
    private val staging: PlatformBuffer = memory.allocate(STAGING_BYTES.bytes)
    private val driven = session.under(Carrier { above, _ -> layer.also { it.above = above } })

    private var phase: Phase = Phase.Open
    private var input = Input.Open
    private var ours = Ours.Open
    private var tail: Tail = Tail.Open

    /** The times the lane must run again by: the machine's, the close handshake's, the send room's; [NEVER] for none. */
    private var machineWakeAt = NEVER
    private var closeDeadline = NEVER
    private var roomRetryAt = NEVER
    private var armedAt = NEVER
    private var flushedAt = Nanos(0)

    suspend fun run(): End {
        val timers = CoroutineScope(currentCoroutineContext() + Job())
        try {
            driven.opened(LinkInfo.ByteStream, wake, clock.now())
            turn()
            while (true) {
                when (val now = phase) {
                    is Phase.Over -> {
                        return now.end
                    }

                    else -> {
                        arm(timers)
                        take(events.receive())
                        while (true) take(events.tryReceive().getOrNull() ?: break)
                        turn()
                    }
                }
            }
        } catch (e: Throwable) {
            if (phase !is Phase.Over) endWith(if (e is CancellationException) End.WeFinished else End.Threw(e), clock.now())
            throw e
        } finally {
            timers.cancel()
            link.drop()
            staging.freeNativeMemory()
        }
    }

    private fun take(event: Event) {
        when (event) {
            is Event.Message -> if (input == Input.Stopped) held.addAndFetch(-event.total.toLong()).let { } else pending.addLast(event)
            is Event.Overran -> tail = Tail.Overran(event.which, event.bound)
            is Event.Closed -> tail = Tail.Closed(event.code, event.reason)
            Event.Wake -> Unit
            Event.Timer -> armedAt = NEVER
        }
    }

    // ── a turn: what the machine was offered, then what it owes ────────────────────────────────────────────────────

    private fun turn() {
        var rounds = 0
        while (phase !is Phase.Over) {
            val now = clock.now()
            offer(now)
            if (phase is Phase.Over) return
            val again = flush(now)
            if (phase is Phase.Over) return
            if (!again || ++rounds > MAX_ROUNDS) break
        }
        if (phase is Phase.Over) return
        val now = clock.now()
        if (pending.isEmpty() || input == Input.Stopped) settle(now)
        if (phase == Phase.CloseSent && now.raw >= closeDeadline) endWith(End.Lost(WsLoss.CloseTimedOut), now)
    }

    /** The platform's last word becomes the link's end, once every message before it was offered. */
    private fun settle(now: Nanos) {
        when (val t = tail) {
            Tail.Open -> {
                Unit
            }

            is Tail.Overran -> {
                link.closeWithoutCode()
                endWith(End.Overrun(t.which, t.bound), now)
            }

            is Tail.Closed -> {
                endWith(closedEnd(t.code, t.reason), now)
            }
        }
    }

    private fun closedEnd(
        code: Int,
        reason: String,
    ): End =
        when {
            code == ABNORMAL -> End.Lost(LossKind.Other)
            phase == Phase.CloseSent -> End.WeClosed(codes.decode(layer.closeCode.toLong()))
            else -> End.PeerClosed(codes.decode(code.toLong()), PeerReason.of(reason))
        }

    private val lent = Lent()

    private fun offer(now: Nanos) {
        while (phase !is Phase.Over && input == Input.Open) {
            val msg = pending.firstOrNull() ?: return
            if (!msg.checked) {
                msg.checked = true
                if (msg.kind == WsKind.Text && checksText && !checkText(msg, now)) return
            }
            lent.msg = msg
            layer.receiving = msg.kind
            layer.textProof = msg.proof
            val start = msg.bytes.position()
            var again = true
            while (again) {
                val before = msg.bytes.position()
                val answer = driven.onBytes(lent, Mark.EndOfMessage, now)
                val at = msg.bytes.position()
                if (at < before || at > msg.bytes.limit()) throw PushReadPastOffered(at, start, msg.bytes.limit())
                val consumed = at - before
                val unread = msg.bytes.remaining()
                again = false
                answer.fold(
                    more = {},
                    atLeast = { bytes -> again = consumed > 0 && unread >= bytes.inWholeBytes },
                    hold = { input = Input.Held },
                    stop = { _ -> input = Input.Stopped },
                )
                // An empty message has no unread bytes to show it was refused: a pause during its offer is the refusal.
                if (layer.pauses == PushPause.Reader && (unread > 0 || msg.total == 0)) input = Input.Paused
                if (unread == 0 || input != Input.Open) break
            }
            val unread = msg.bytes.remaining()
            when {
                input == Input.Stopped -> {
                    discardAll()
                    return
                }

                // The machine paused instead of taking the empty message: it stays first in line, offered again on the resume.
                unread == 0 && msg.total == 0 && input == Input.Paused -> {
                    return
                }

                unread == 0 -> {
                    pending.removeFirst()
                    held.addAndFetch(-(msg.total - msg.kept).toLong()).let { }
                }

                input == Input.Held || input == Input.Paused -> {
                    return
                }

                else -> {
                    pending.removeFirst()
                    held.addAndFetch(-(msg.total - msg.kept).toLong()).let { }
                    endWith(End.Truncated(com.ditchoom.outcome.FrameKind.None, (msg.total).toLong(), (msg.total - unread).toLong()), now)
                    return
                }
            }
        }
    }

    /**
     * Checks a text message's bytes once, in place, before the machine is offered any: its proof rides with it. Ill-formed UTF-8 fails the
     * connection with 1007 (RFC 6455 §8.1) and nothing of the message is offered; false then.
     */
    private fun checkText(
        msg: Event.Message,
        now: Nanos,
    ): Boolean {
        textChecker.reset()
        val from = msg.bytes.position()
        if (textChecker.check(msg.bytes, from, msg.bytes.limit()) && textChecker.atBoundary) {
            msg.proof = textChecker.proof
            return true
        }
        link.close(WsCloseCode.InvalidPayload.raw, "")
        endWith(WsViolation.InvalidUtf8, now)
        return false
    }

    private fun discardAll() {
        while (true) {
            val msg = pending.removeFirstOrNull() ?: return
            held.addAndFetch(-(msg.total - msg.kept).toLong()).let { }
        }
    }

    /** Runs the machine's flush; true when another offer-and-flush round is due. */
    private fun flush(now: Nanos): Boolean {
        flushedAt = now
        roomRetryAt = NEVER
        val next = driven.onFlush(outlet, now)
        if (boundaryEachFlush()) sendStaged()
        var again = input == Input.Held && pending.isNotEmpty()
        if (input == Input.Held) input = Input.Open
        if (input == Input.Paused && layer.pauses == PushPause.No) {
            input = Input.Open
            again = pending.isNotEmpty()
        }
        next.fold(
            idle = { machineWakeAt = NEVER },
            wakeAt = { machineWakeAt = it.raw },
            reoffer = {
                machineWakeAt = NEVER
                again = pending.isNotEmpty()
            },
            abort = { code ->
                link.closeWithoutCode()
                endWith(End.WeReset(code), now)
            },
        )
        if (phase !is Phase.Over && ours == Ours.FinishOwed) {
            ours = Ours.Finished
            phase = Phase.CloseSent
            closeDeadline = deadline(now.raw, request.closeWithin)
            link.close(layer.closeCode, layer.closeReason)
        }
        return again && phase !is Phase.Over
    }

    private fun boundaryEachFlush(): Boolean = request.boundary == WsBoundary.EachFlush

    private fun endWith(
        end: End,
        now: Nanos,
    ) {
        if (phase is Phase.Over) return
        phase = Phase.Over(end)
        discardAll()
        driven.onEnd(end, now)
    }

    private fun arm(timers: CoroutineScope) {
        val at = minOf(machineWakeAt, closeDeadline, roomRetryAt)
        if (at == NEVER || at >= armedAt) return
        armedAt = at
        timers.launch {
            clock.sleepUntil(Nanos(at))
            events.trySend(Event.Timer)
        }
    }

    // ── what the machine is lent ───────────────────────────────────────────────────────────────────────────────────

    private inner class Lent : Inlet {
        lateinit var msg: Event.Message

        override val bytes: ReadBuffer get() = msg.bytes

        override fun keep(length: Int): ByteSegments = keepOf(length, UncountedCredit)

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments = keepOf(length, credit)

        private fun keepOf(
            length: Int,
            credit: Credit,
        ): ByteSegments {
            val b = msg.bytes
            if (length < 0 || length > b.remaining()) throw KeptPastOffered(length, b.remaining())
            val at = b.position()
            val limit = b.limit()
            b.setLimit(at + length)
            val slice = b.slice()
            b.setLimit(limit)
            b.position(at + length)
            msg.kept += length
            return byteSegmentsOfRun(slice, PushKept(length, held, credit, wake).release)
        }
    }

    private val outlet =
        object : Outlet {
            override fun buffer(): com.ditchoom.buffer.WriteBuffer {
                if (ours != Ours.Open) throw PushWroteAfterFinished()
                return staging
            }

            override fun cut(mark: Mark) {
                if (ours != Ours.Open) throw PushWroteAfterFinished()
                when (mark) {
                    Mark.EndOfMessage -> {
                        sendStaged()
                    }

                    Mark.Finished -> {
                        sendStaged()
                        ours = Ours.FinishOwed
                    }

                    else -> {
                        Unit
                    }
                }
            }

            override fun link(
                body: ByteSegments,
                mark: Mark,
            ): Put {
                if (ours != Ours.Open) throw PushWroteAfterFinished()
                val size = body.size.inWholeBytes.toInt()
                val queued = link.bufferedAmount
                if (queued > 0 && queued + size > limits.maxQueuedSendBytes.inWholeBytes) {
                    roomRetryAt = flushedAt.raw + ROOM_POLL_NANOS
                    return Put.Full
                }
                if (size == 0 && mark != Mark.None && staging.position() == 0) {
                    // An empty message (RFC 6455 §5.6) is still one message: nothing staged, nothing to run, yet the platform is sent it.
                    sendEmpty()
                    body.close()
                    cut(mark)
                    return Put.Taken
                }
                if (mark == Mark.None) {
                    if (size > staging.remaining()) return Put.Full
                    body.forEachRunInPlace { staging.write(it) }
                    body.close()
                    return Put.Taken
                }
                if (staging.position() == 0 && body.runCountOf() <= 1) {
                    // One run, nothing staged: the platform takes the run itself (it copies before send returns).
                    body.forEachRunInPlace { link.send(layer.sendKind, it) }
                    body.close()
                } else if (size <= staging.remaining()) {
                    body.forEachRunInPlace { staging.write(it) }
                    body.close()
                    sendStaged()
                } else {
                    val whole = memory.allocate((staging.position() + size).bytes)
                    staging.setLimit(staging.position())
                    staging.position(0)
                    whole.write(staging)
                    staging.resetForWrite()
                    body.forEachRunInPlace { whole.write(it) }
                    body.close()
                    whole.resetForRead()
                    link.send(layer.sendKind, whole)
                    whole.freeNativeMemory()
                }
                cut(mark)
                return Put.Taken
            }
        }

    /** Sends a message of no bytes. */
    private fun sendEmpty() {
        staging.setLimit(0)
        staging.position(0)
        link.send(layer.sendKind, staging)
        staging.resetForWrite()
    }

    /** Sends what was written since the last message as one message. */
    private fun sendStaged() {
        val end = staging.position()
        if (end == 0) return
        staging.setLimit(end)
        staging.position(0)
        link.send(layer.sendKind, staging)
        staging.resetForWrite()
    }

    private companion object {
        const val NEVER = Long.MAX_VALUE
        const val STAGING_BYTES = 64 * 1024
        const val MAX_ROUNDS = 10_000
        const val ABNORMAL = 1006

        /** How long the lane waits before it looks at the platform's send room again. */
        const val ROOM_POLL_NANOS = 4_000_000L
    }
}

/** What a slice kept without a credit counts to: never read. */
private val UncountedCredit = Credit()

/** A message kept past the call that lent it: its bytes stay counted held until it is released, once, from any thread. */
private class PushKept(
    private val length: Int,
    private val held: AtomicLong,
    private val credit: Credit,
    private val wake: LaneWake,
) {
    private val state = AtomicInt(1)

    val release =
        RunRelease {
            if (state.compareAndSet(1, 0)) {
                held.addAndFetch(-length.toLong()).let { }
                if (credit !== UncountedCredit) credit.released(length.bytes, wake)
            }
        }
}
