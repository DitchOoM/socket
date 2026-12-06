@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outcome
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.Want
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * The protocol the pump tests run: frames of a 4-byte big-endian length and that many bytes, both ways. What a frame
 * says is what the test scripted: `keep` keeps its payload (zero-copy) until the test releases it, `abort` answers
 * `Next.abort(7)`, `stop` answers `Want.stop(9)`, `wake` asks for a flush 50 ms on; anything else is delivered.
 *
 * Each link's machine reports to [events] (a test reads it from its own coroutine); the machine never waits on it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Frames(
    /** Keep every payload as a [Kept] instead of reading it in place. */
    private val keepAll: Boolean = false,
) : MachineFactory<Unit> {
    val events = Channel<String>(Channel.UNLIMITED)
    val received = Channel<ReadBuffer>(Channel.UNLIMITED)
    val kept = Channel<Kept>(Channel.UNLIMITED)
    val ends = CompletableDeferred<End<*>>()
    val built = AtomicInt(0)
    val zeroRoomSeen = CompletableDeferred<Unit>()
    val roomOuts = AtomicInt(0)
    lateinit var current: FrameMachine

    override fun machine(
        session: Session<Unit>,
        link: LinkAttempt<Unit>,
    ): Machine {
        built.incrementAndFetch()
        events.trySend("built $link")
        return FrameMachine(this, session, keepAll).also { current = it }
    }

    override fun verdict(end: End<*>): End<Unit> = unitVerdict(end)
}

@OptIn(ExperimentalAtomicApi::class)
internal class FrameMachine(
    private val frames: Frames,
    private val session: Session<Unit>,
    private val keepAll: Boolean,
) : Machine {
    val owed = ArrayDeque<Send>()
    private var finishOwed = false
    private var finished = false
    private var abortOwed = false
    private var wakeAt = Long.MAX_VALUE
    private val finishing = ArrayList<Seq>()

    private fun roomOut() {
        frames.roomOuts.incrementAndFetch()
        frames.zeroRoomSeen.complete(Unit)
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        while (bytes.remaining() >= 4) {
            val at = bytes.position()
            val length = bytes.getInt(at)
            if (bytes.remaining() < 4 + length) return Want.atLeast(4 + length)
            bytes.position(at + 4)
            if (keepAll) {
                val kept = input.keep(length)
                frames.kept.trySend(kept)
                frames.events.trySend("kept $length")
                continue
            }
            val view = bytes.slice()
            view.setLimit(length)
            val copy = BufferFactory.managed().allocate(length)
            copy.write(view)
            copy.resetForRead()
            bytes.position(at + 4 + length)
            when (val text = if (length <= 8) copy.slice().readString(length) else "") {
                "abort" -> abortOwed = true
                "stop" -> {
                    frames.events.trySend("stop")
                    return Want.stop(ResetCode(9))
                }
                "wake" -> wakeAt = now.raw + 50_000_000
                else -> {
                    frames.received.trySend(copy)
                    if (text.isNotEmpty()) frames.events.trySend("got $text")
                }
            }
        }
        if (mark == Mark.Finished) {
            frames.events.trySend("peer finished")
            finishOwed = true
        }
        return if (bytes.remaining() == 0) Want.More else Want.atLeast(4)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (abortOwed) return Next.abort(ResetCode(7))
        if (wakeAt != Long.MAX_VALUE && now.raw >= wakeAt) {
            wakeAt = Long.MAX_VALUE
            frames.events.trySend("woke")
        }
        // After our Mark.Finished the outlet takes nothing more, not even a look at its room.
        if (finished) return Next.Idle
        val buffer = out.buffer()
        while (owed.isNotEmpty()) {
            val send = owed.first()
            val size = send.body.remaining()
            if (size > LINKED) {
                // A large body goes by reference behind its header.
                if (buffer.remaining() < 4) {
                    roomOut()
                    break
                }
                buffer.writeInt(size)
                if (out.link(send.body.slice(), Mark.EndOfMessage) == Put.Full) {
                    buffer.position(buffer.position() - 4)
                    roomOut()
                    break
                }
            } else {
                if (buffer.remaining() < 4 + size) {
                    roomOut()
                    break
                }
                buffer.writeInt(size)
                buffer.write(send.body.slice())
            }
            owed.removeFirst()
            check(session.settle(send.seq, Outcome(1)) == Settle.Settled)
        }
        if (finishOwed && owed.isEmpty() && !finished) {
            finished = true
            out.cut(Mark.Finished)
            for (seq in finishing) check(session.settle(seq, Outcome(0)) == Settle.Settled)
            finishing.clear()
        }
        return if (wakeAt == Long.MAX_VALUE) Next.Idle else Next.wakeAt(Nanos(wakeAt))
    }

    override fun onEnd(
        end: End<*>,
        now: Nanos,
    ) {
        frames.events.trySend("end $end")
        frames.ends.complete(end)
    }

    /** Our orderly end, after what is owed; [seq] settles once it is cut. On the lane (from an op). */
    fun finish(seq: Seq) {
        finishOwed = true
        finishing.add(seq)
    }
}

/** Sends one frame with [body] (read, never moved). */
internal class Send(
    private val frames: Frames,
    val body: ReadBuffer,
) : Op() {
    var seq = Seq(-1)
    val done = CompletableDeferred<String>()

    override fun run(now: Nanos) {
        frames.current.owed.addLast(this)
    }

    override fun settled(outcome: Outcome) {
        done.complete("sent")
    }

    override fun ended(end: End<*>) {
        done.complete("ended $end")
    }
}

/** Ends our side once what is owed is written. */
internal class Finish(
    private val frames: Frames,
) : Op() {
    var seq = Seq(-1)

    override fun run(now: Nanos) {
        frames.current.finish(seq)
    }

    override fun settled(outcome: Outcome) = Unit

    override fun ended(end: End<*>) = Unit
}

/** Reserves and submits [op] on [session], or fails the test. */
internal fun Session<Unit>.send(
    frames: Frames,
    body: ReadBuffer,
): Send {
    val op = Send(frames, body)
    reserve(op, { error("full") }, { error("ended $it") }) { op.seq = it }
    check(submit(op.seq) == Submit.Queued)
    return op
}

internal fun Session<Unit>.finish(frames: Frames) {
    val op = Finish(frames)
    reserve(op, { error("full") }, { error("ended $it") }) { op.seq = it }
    check(submit(op.seq) == Submit.Queued)
}

private const val LINKED = 1024

/** A link's end in the codes of a protocol that has none. */
internal fun unitVerdict(end: End<*>): End<Unit> =
    when (end) {
        is End.ByPeer.Finished<*> -> End.ByPeer.Finished(Unit, end.reason, end.trailers)
        is End.ByPeer.Reset<*> -> End.ByPeer.Reset(Unit, end.reason)
        End.ByUs.Finished -> End.ByUs.Finished
        is End.ByUs.Reset<*> -> End.ByUs.Reset(Unit)
        is End.Failed.Link -> end
        is End.Failed.Bound -> end
        is End.Failed.Protocol<*> -> End.Failed.Protocol.Violation(Unit, end.detail)
    }

/** A frame: 4-byte length then [text]'s UTF-8. */
internal fun frame(text: String): ReadBuffer {
    val body = text.encodeToByteArray()
    val b = BufferFactory.managed().allocate(4 + body.size)
    b.writeInt(body.size)
    b.writeBytes(body)
    b.resetForRead()
    return b
}

/** A buffer of [text]'s UTF-8 (a frame body). */
internal fun body(text: String): ReadBuffer {
    val bytes = text.encodeToByteArray()
    val b = BufferFactory.managed().allocate(bytes.size)
    b.writeBytes(bytes)
    b.resetForRead()
    return b
}

/** A body of [size] bytes, byte i = (i * 31 + seed) and 0xff. */
internal fun pattern(
    size: Int,
    seed: Int,
): ReadBuffer {
    val b = BufferFactory.managed().allocate(size)
    for (i in 0 until size) b.writeByte(((i * 31 + seed) and 0xff).toByte())
    b.resetForRead()
    return b
}

/** Whether [b] (position to limit) is [pattern] ([size], [seed]). */
internal fun isPattern(
    b: ReadBuffer,
    size: Int,
    seed: Int,
): Boolean {
    if (b.remaining() != size) return false
    val at = b.position()
    for (i in 0 until size) if (b[at + i] != ((i * 31 + seed) and 0xff).toByte()) return false
    return true
}
