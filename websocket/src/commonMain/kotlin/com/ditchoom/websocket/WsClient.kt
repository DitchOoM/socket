@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.message.Boundary
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * The app-facing client: a [Session] whose machine hands whole messages up and links sends down, run on [link], a
 * transport that offers the [WsMessages] capability (the WebSocket carrier over a socket, or the browser's own
 * WebSocket). [closeWithin] bounds the orderly close; [sendable] says which close codes [link] can send (a page's WebSocket sends only 1000 and 3000–4999). No reconnect:
 * one connection, one end.
 */
internal class WsClient(
    private val link: Transport,
    private val closeWithin: Duration,
    limits: Limits,
    private val sendable: (SendableCloseCode) -> Boolean = { true },
) : MachineFactory {
    val inbox = Inbox(1, limits.maxMessageBytes.inWholeBytes, link.memory, this::refuseOversize)

    private val session: Session = Session(this, limits, Reconnect.Never)
    private val ws = WebSocket(this)

    /** Sends recorded on the lane, taken by the machine's flush in order. Lane only. */
    private val owed = ArrayDeque<SendOp>()
    private var closeOwed = false
    private var closeCode = SendableCloseCode.Normal
    private var closeReason = CloseReason.None
    private var current: Top? = null

    suspend fun <R> use(block: suspend CoroutineScope.(WebSocket) -> R): R =
        coroutineScope {
            val runner =
                launch {
                    try {
                        inbox.end(session.runOn(link).last.asEnd())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Our own code threw (a machine, the carrier, the pump): the session ended every waiter with
                        // End.Threw; the inbox ends the same way, so no receiver waits forever.
                        inbox.end(End.Threw(e))
                    }
                }
            try {
                block(ws)
            } finally {
                withContext(NonCancellable) {
                    if (inbox.state.value is StreamState.Open) {
                        closeAs(SendableCloseCode.Normal, CloseReason.None)
                        withTimeoutOrNull(closeWithin + closeWithin) { inbox.awaitEnd() }
                    }
                    session.close(closeWithin, EndCode.None)
                    if (inbox.state.value is StreamState.Open) runner.cancel()
                    runner.join()
                    inbox.discardAll()
                }
            }
        }

    suspend fun send(text: String): Outcome<Unit, Failure> {
        val body = link.memory.allocate((text.length * 3).bytes)
        body.writeText(text, Utf8.Lenient)
        body.resetForRead()
        // Lent to the lane until the send settles; given back once it has (a cancelled send leaves it to the memory's owner).
        val outcome = submit(SendOp(this, WsKind.Text, body))
        body.freeNativeMemory()
        return outcome
    }

    /** [bytes] as a message of [kind]; text is checked here (RFC 6455 §5.6) unless it is [Utf8Bytes], whose type says it was. */
    suspend fun send(
        bytes: ReadBuffer,
        kind: WsKind,
    ): Outcome<Unit, Failure> {
        if (kind == WsKind.Text) {
            when (val made = Utf8Bytes.check(bytes)) {
                is Utf8Made.Malformed -> return Outcome.failed(WsTextRefused.Malformed(made.at))
                is Utf8Made.Checked -> Unit
            }
        }
        return submit(SendOp(this, kind, bytes))
    }

    /** Already-checked text: no second pass over the bytes. */
    suspend fun send(utf8: Utf8Bytes): Outcome<Unit, Failure> = submit(SendOp(this, WsKind.Text, utf8.bytes))

    /** [write] puts the text straight into the buffer the carrier will frame, [size] bytes of room; what it wrote is checked, then sent as text. */
    suspend fun sendText(
        size: ByteCount,
        write: (WriteBuffer) -> Unit,
    ): Outcome<Unit, Failure> {
        val body = link.memory.allocate(size)
        try {
            write(body)
            body.resetForRead()
            when (val made = Utf8Bytes.check(body)) {
                is Utf8Made.Malformed -> return Outcome.failed(WsTextRefused.Malformed(made.at))
                is Utf8Made.Checked -> Unit
            }
            return submit(SendOp(this, WsKind.Text, body))
        } finally {
            body.freeNativeMemory()
        }
    }

    private suspend fun submit(op: SendOp): Outcome<Unit, Failure> =
        session.reserve(
            op,
            full = { Outcome.failed(Busy(BusyKind.Queue)) },
            ended = { Outcome.failed(it) },
            reserved = { seq ->
                op.seq = seq
                suspendCancellableCoroutine<Outcome<Unit, Failure>> { c ->
                    op.waiter = c
                    // A place the session no longer holds (Submit.Gone, Settle.AlreadySettled) is ended by the session's own sweep, which resumes this waiter.
                    session.submit(seq).let { }
                    c.invokeOnCancellation { session.abandon(seq).let { } }
                }
            },
        )

    suspend fun close(
        code: SendableCloseCode,
        reason: CloseReason,
    ): WsClose {
        if (!sendable(code)) return WsClose.NotSendableHere(code)
        closeAs(code, reason)
        return WsClose.Ended(inbox.awaitEnd())
    }

    private fun closeAs(
        code: SendableCloseCode,
        reason: CloseReason,
    ) {
        val op = CloseOp(this, code, reason)
        session.reserve(op, full = { Unit }, ended = { Unit }, reserved = { seq -> session.submit(seq).let { } })
    }

    // ── MachineFactory ──────────────────────────────────────────────────────────────────────────────────────────

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = Top(session).also { current = it }

    override fun verdict(end: Failure): Failure = end

    /** The reader met a message past its limit: close with 1009 (RFC 6455 §7.4.1), or as near as this platform can send. */
    private fun refuseOversize(over: End.Overrun) {
        closeAs(
            if (sendable(SendableCloseCode.MessageTooBig)) SendableCloseCode.MessageTooBig else SendableCloseCode.Normal,
            CloseReason.None,
        )
    }

    // ── on the lane ─────────────────────────────────────────────────────────────────────────────────────────────

    fun owe(op: SendOp) {
        owed.addLast(op)
    }

    fun oweClose(
        code: SendableCloseCode,
        reason: CloseReason,
    ) {
        if (closeOwed) return
        closeOwed = true
        closeCode = code
        closeReason = reason
    }

    /** The machine of the one link: each piece of a message to the inbox as the carrier offers it, owed sends linked as messages. */
    private inner class Top(
        private val session: Session,
    ) : Machine {
        private var finished = false
        private var intake = Intake.Open

        private fun messages(): WsMessages = session.capability<WsMessages, WsMessages>({ it }, { throw NoCarrier() })

        private fun proofs(): WsTextProofs = session.capability<WsTextProofs, WsTextProofs>({ it }, { throw NoCarrier() })

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (mark == Mark.Finished) return Want.More
            val n = input.bytes.remaining()
            if (n == 0 && mark != Mark.EndOfMessage) return Want.More
            val ws = messages()
            // One piece at a time: while the reader still holds the last one, take nothing and pause. The reader's release wakes
            // the lane, the next flush resumes, and the carrier offers this piece again.
            if (!inbox.hasRoom()) {
                intake = Intake.Paused
                ws.pause()
                return Want.More
            }
            val boundary = if (mark == Mark.EndOfMessage) Boundary.End else Boundary.More
            // Text is already checked: the carrier below validated this piece in place (Utf8Window.validate, a split character carried in
            // its state) before offering it, and failed the connection with 1007 had a byte been bad (RFC 6455 §5.6, §8.1). The proof
            // is exposed by type: WsMessage.utf8() and ReceivedMessage.textCheck. A second check here would walk the piece twice.
            inbox.textCheck = ws.textCheck
            val kept = if (n == 0) EMPTY_PIECE else handleOf(input.keep(n))
            inbox.offer(ws.receiving, kept, boundary, ws.wake, if (boundary == Boundary.End) proofs().textProof else Utf8Checked.Empty)
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            val resumed = intake == Intake.Paused && inbox.hasRoom()
            if (resumed) {
                intake = Intake.Open
                messages().resume()
            }
            val next = flushOwed(out)
            return if (resumed) Next.Reoffer else next
        }

        private fun flushOwed(out: Outlet): Next {
            if (finished) return Next.Idle
            val ws = messages()
            while (owed.isNotEmpty()) {
                val op = owed.first()
                ws.sending(op.kind)
                // The caller's body, lent until its send settles: linked as a run with nothing to release.
                val body = byteSegmentsOfRun(op.body, Lent)
                if (out.link(body, Mark.EndOfMessage) == Put.Full) {
                    body.close()
                    return Next.Idle
                }
                owed.removeFirst()
                session.settle(op.seq, OpResult(0)).let { }
            }
            if (closeOwed) {
                finished = true
                ws.closeWith(closeCode, closeReason)
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            inbox.end(end.asEnd())
        }
    }
}

/** Whether the machine takes bytes: paused while the reader holds a piece. */
private enum class Intake { Open, Paused }

/** One send: recorded on the lane, linked by the next flush, settled once the carrier took it. */
internal class SendOp(
    private val client: WsClient,
    val kind: WsKind,
    val body: ReadBuffer,
) : Op() {
    var seq = Seq(-1)
    var waiter: CancellableContinuation<Outcome<Unit, Failure>>? = null

    /** What waits for a link counts toward the session's queued-send bound ([com.ditchoom.sansio.Limits.maxQueuedSendBytes]); read once, as it is placed. */
    override val sendBytes: ByteCount get() = body.remaining().bytes

    override fun run(now: Nanos) = client.owe(this)

    override fun save(into: CallBuilder) {
        val _ = into.kind("send").number(kind.opcode.toLong()).content(body)
    }

    override fun settled(outcome: OpResult) {
        waiter?.resume(Outcome.Ok)
    }

    override fun ended(end: Failure) {
        waiter?.resume(Outcome.failed(end))
    }
}

/** The orderly close, recorded on the lane. */
private class CloseOp(
    private val client: WsClient,
    private val code: SendableCloseCode,
    private val reason: CloseReason,
) : Op() {
    override fun run(now: Nanos) = client.oweClose(code, reason)

    override fun save(into: CallBuilder) {
        val _ = into.kind("close").number(code.raw.toLong()).text(reason.text)
    }

    override fun settled(outcome: OpResult) = Unit

    override fun ended(end: Failure) = Unit
}

/** The machine was built without a WebSocket carrier beneath it. A bug in the stack's assembly. */
internal class NoCarrier : IllegalStateException()

/** A run over a caller's body, which stays the caller's: nothing to give back. Made once. */
private val Lent = RunRelease { }

/** An empty piece: nothing kept, so no handle (a handle's index is never negative). */
internal const val EMPTY_PIECE = Long.MIN_VALUE
