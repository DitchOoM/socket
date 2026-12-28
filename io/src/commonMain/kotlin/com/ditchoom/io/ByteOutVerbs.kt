@file:MustUseReturnValues
@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.segmentsRunTotal
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * Sends every remaining byte of [bytes], waiting while the peer takes none. They are borrowed until this returns, so the caller
 * still frees them, and their position moves past what was sent: to the limit once this answers success, and never past a byte that was not
 * handed over when it does not (bytes behind the position may be out too, unless the link goes on: then none is). The limit stays where it was.
 * For every outcome, sent, refused, past [policy]'s bound or cancelled: the link never frees [bytes], never gives them back to a pool, and keeps no reference to them once the call has returned or thrown. Safe from any number of coroutines: each call's bytes go out whole.
 *
 * The failure is the [com.ditchoom.outcome.End] the link came to, or [com.ditchoom.outcome.DeadlinePassed] once [policy]'s
 * bound passed. A bound that passes before any byte of [bytes] left leaves the link as it was (nothing of the message is out);
 * one that passes with part of them out ends the link. A write that ends as cancelled may have been sent whole.
 *
 * On a TCP socket each awaited write goes out at once (no-delay is always on, the system never holds a small one back to join
 * it to the next), so a flood of tiny writes, each awaited, sends a segment each. Many small messages belong in [write] with a
 * codec, or in one buffer built with `write { ... }`. A gathered write ([ByteSegments]) is not one message under TLS on the JVM, Android and
 * native Linux: each of its buffers is sealed as a record of its own.
 */
suspend inline fun ByteOut.write(
    bytes: ReadBuffer,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    var sent = sends.sendNow(bytes, policy)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
    if (sends.turnDue()) sends.giveTurn()
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

/**
 * Writes every byte of [segments] and takes them over at the call, whatever the outcome: nothing to close, and a later use
 * of [segments] throws `SegmentsGone`. The runs are written in place, no copy of this function's own, and go back to their
 * memory once the link has taken them. Safe from any number of coroutines: each call's bytes go out whole.
 *
 * The failure is the [com.ditchoom.outcome.End] the link came to, or [com.ditchoom.outcome.DeadlinePassed] once [policy]'s
 * bound passed, which ends the link only when part of [segments] already left.
 */
suspend inline fun ByteOut.write(
    segments: ByteSegments,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    var sent: Any = Unit
    try {
        if (segmentsRunTotal(handleOf(segments)) > 1) {
            sent = sends.sendRunsNow(segments, policy)
            if (sent !== Unit && sent !is Failure) sent = sends.sendRunsWaiting(sent, segments, policy)
        } else {
            segments.forEachRunInPlace { run ->
                sent = sends.sendRunNow(segments, 0, run, policy)
                if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, run, policy)
            }
        }
    } finally {
        segments.close()
    }
    if (sends.turnDue()) sends.giveTurn()
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

/**
 * Builds one write in this link's own [memory][ByteOut.memory] and sends it whole: the bytes are written where [build]
 * put them, nothing copied on the way to the operating system. On a datagram link it is one datagram, on a stream one
 * write that no other caller's bytes interleave.
 *
 * ```
 * socket.write { writeInt(42); writeText("hi") }.orReturn { why -> return why }
 * ```
 *
 * When [build] throws, nothing is sent, the memory is given back, the link goes on, and the answer is
 * [com.ditchoom.outcome.NotEncoded] with what it threw: the next write is as good as if this one was never made. A cancellation
 * is not that: it is thrown as it is.
 */
suspend inline fun ByteOut.write(
    policy: Deadline = writePolicy,
    build: WriteBuffer.() -> Unit,
): Outcome<Unit> {
    val sends = scopedSends
    val chain = sends.chain()
    try {
        try {
            chain.build()
        } catch (e: Throwable) {
            chain.release()
            if (e is Exception && e !is CancellationException) return Outcome.failed(NotEncoded(e))
            throw e
        }
        return write(byteSegmentsOf(chain.sealHandle()), policy)
    } finally {
        sends.chainDone()
    }
}

/**
 * Forwards the next bytes of this link to [out] in place, as a proxy does: one [read] whose block writes what it was lent,
 * nothing copied and nothing allocated. Answers the read's failure, or the write's.
 * [policy] bounds the read; the write waits as [out]'s own [writePolicy][ByteOut.writePolicy] says.
 *
 * ```
 * while (true) client.forwardTo(server).orReturn { why -> return why }
 * ```
 */
suspend inline fun ByteIn.forwardTo(
    out: ByteOut,
    policy: Deadline = readPolicy,
): Outcome<Unit> {
    var failed: Failure? = null
    val read = read(policy) { out.write(this).fold({ }, { failed = it }) }
    val why = failed
    return if (why != null) Outcome.failed(why) else read
}

/**
 * Sends the lent bytes of a read in place, as an echo or a proxy does (`readEach { send(this) }`): every remaining byte of
 * [lent], moved past; no copy of this function's own. They are still lent: valid only while the read's block runs.
 */
suspend inline fun ByteOut.write(
    lent: Lent,
    policy: Deadline = writePolicy,
): Outcome<Unit> = write(lent.unguarded(), policy)

/**
 * [value] as [encoder] writes it, sent as [write] sends bytes. When [encoder] throws, nothing is sent and the link goes on: the
 * answer is [com.ditchoom.outcome.NotEncoded] with what it threw (a cancellation is thrown as it is).
 * The memory it was encoded in goes back whatever the outcome: sent, failed, past [policy]'s bound, or cancelled.
 */
suspend inline fun <T> ByteOut.write(
    value: T,
    encoder: Encoder<T>,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    val bytes =
        try {
            sends.valueNow(value, encoder)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return Outcome.failed(NotEncoded(e))
        }
    var sent: Any = bytes
    if (bytes is PlatformBuffer) {
        try {
            sent = sends.sendNow(bytes, policy)
            if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
        } finally {
            sends.sendDone(bytes)
        }
    } else if (bytes !== Unit && bytes !is Failure) {
        try {
            sent = sends.valueWaiting(value, encoder, policy)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return Outcome.failed(NotEncoded(e))
        }
    }
    if (sends.turnDue()) sends.giveTurn()
    return if (sent is Failure) Outcome.failed(sent) else Outcome.Ok
}

/**
 * Writes [value] as [codec] encodes it, to leave with the other writes of the same turn in one gather: a small value is
 * encoded straight into the link's pending run (no handle, no chain, no thread hop, no allocation), and everything written
 * since the caller's dispatcher last ran leaves when it next does, so a burst is one operating-system call and nothing
 * waits on a timer. A value over a run is encoded on a worker and written whole, after what was written before it.
 *
 * Returns once [value] is owed, not once the peer has it: a failure of the send surfaces from the next write or from [flush].
 * A writer that finds the link owing its high mark waits until it owes less than its low mark ([policy] bounds the wait).
 * When [codec] throws, nothing is taken, the link goes on and the answer is [com.ditchoom.outcome.NotEncoded] with what it
 * threw (a cancellation is thrown as it is). On a link that does not batch this is [send].
 */
suspend inline fun <T> ByteOut.write(
    value: T,
    codec: Codec<T>,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val sends = scopedSends
    val context = coroutineContext
    var done: Any
    try {
        done = sends.appendNow(codec, value, context)
        if (done !== Unit && done !is Failure) done = sends.appendWaiting(codec, value, policy, context)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        return Outcome.failed(NotEncoded(e))
    }
    return if (done is Failure) Outcome.failed(done) else Outcome.Ok
}

/** Waits until every [write] before it has left the link, answering the failure of the send that met one. */
suspend inline fun ByteOut.flush(policy: Deadline = writePolicy): Outcome<Unit> {
    val done = scopedSends.flushed(policy)
    return if (done is Failure) Outcome.failed(done) else Outcome.Ok
}
