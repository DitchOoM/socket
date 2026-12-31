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
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.WriteFailed
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * Sends every remaining byte of [bytes], behind all that was [queued][queue] before it, waiting while the peer takes none. Success says that the
 * link took them, and all that was queued before them ([ByteOut] says what that means on each link). They are borrowed until this returns, so the caller
 * still frees them, and their position moves past what was sent: to the limit once this answers success, and never past a byte that was not
 * handed over when it does not (bytes behind the position may be out too, unless the link goes on: then none is). The limit stays where it was.
 * For every outcome, sent, refused, past [policy]'s bound or cancelled: the link never frees [bytes], never gives them back to a pool, and keeps no reference to them once the call has returned or thrown. Safe from any number of coroutines: each call's bytes go out whole.
 *
 * The answer is `Failure`, not a closed list: a stream's own rule may refuse a write (the content of an HTTP answer with no content is
 * `LengthMismatch`), so no list of cases would hold for every stream. The failure is the [com.ditchoom.outcome.End] the link came to, or [com.ditchoom.outcome.DeadlinePassed] once [policy]'s
 * bound passed, or what a message queued before it met: then nothing of [bytes] is sent. A bound that passes before any byte of [bytes] left leaves the link as it was (nothing of the message is out);
 * one that passes with part of them out ends the link. A write that ends as cancelled may have been sent whole.
 *
 * On a TCP socket each awaited write goes out at once (no-delay is always on, the system never holds a small one back to join
 * it to the next), so a flood of tiny writes, each awaited, sends a segment each. Many small messages belong in [queue], or in one buffer built with `write { ... }`. A gathered write ([ByteSegments]) is not one message under TLS on the JVM, Android and
 * native Linux: each of its buffers is sealed as a record of its own.
 */
suspend inline fun ByteOut.write(
    bytes: ReadBuffer,
    policy: Deadline = writePolicy,
): Outcome<Unit, SendFailed> {
    val sends = scopedSends
    var sent = sends.sendNow(bytes, policy)
    if (sent !== Unit && sent !is Failure) sent = sends.sendWaiting(sent, bytes, policy)
    if (sends.turnDue()) sends.giveTurn()
    return if (sent is Failure) Outcome.failed(sendFailed(sent)) else Outcome.Ok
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
): Outcome<Unit, SendFailed> {
    val sends = scopedSends
    var sent: Any = Unit
    try {
        val runs = segmentsRunTotal(handleOf(segments))
        if (runs > 1) {
            sent = sends.sendRunsNow(segments, policy)
            if (sent !== Unit && sent !is Failure) sent = sends.sendRunsWaiting(sent, segments, policy)
        } else if (runs == 0) {
            sent = sends.flushed(policy) // no bytes, and still behind what was queued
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
    return if (sent is Failure) Outcome.failed(sendFailed(sent)) else Outcome.Ok
}

/**
 * Builds one write in this link's own [memory][ByteOut.memory] and sends it whole: the bytes are written where [build]
 * put them, nothing copied on the way to the operating system. On a datagram link it is one datagram, on a stream one
 * write that no other caller's bytes interleave.
 *
 * ```kotlin given="socket: ByteOut"
 * socket.write { writeInt(42); writeText("hi") }.orReturn { return Outcome.failed(it) }
 * ```
 *
 * When [build] throws, nothing is sent, the memory is given back, the link goes on, and the answer is
 * [com.ditchoom.outcome.NotEncoded] with what it threw: the next write is as good as if this one was never made. A cancellation
 * is not that: it is thrown as it is.
 */
suspend inline fun ByteOut.write(
    policy: Deadline = writePolicy,
    build: WriteBuffer.() -> Unit,
): Outcome<Unit, WriteFailed> {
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
 * ```kotlin given="client: ByteIn, server: ByteOut"
 * while (true) client.forwardTo(server).orReturn { return Outcome.failed(it) }
 * ```
 */
suspend inline fun ByteIn.forwardTo(
    out: ByteOut,
    policy: Deadline = readPolicy,
): Outcome<Unit, Failure> {
    var failed: Failure? = null
    val read = read(policy) { out.write(this).fold({ }, { failed = it }) }
    val why = failed
    return if (why != null) Outcome.failed(why) else read
}

/**
 * Sends the lent bytes of a read in place, as an echo or a proxy does (`readEach { write(this) }`): every remaining byte of
 * [lent], moved past; no copy of this function's own. They are still lent: valid only while the read's block runs.
 */
suspend inline fun ByteOut.write(
    lent: Lent,
    policy: Deadline = writePolicy,
): Outcome<Unit, SendFailed> = write(lent.unguarded(), policy)

/**
 * [value] as [encoder] writes it, sent as [write] sends bytes: success says that the link took it, and all that was [queued][queue] before it. A
 * [Codec] is an [Encoder], so this is also the write of a value with a codec; [queue] is the one that does not wait for the link. When [encoder] throws, nothing is sent and the link goes on: the
 * answer is [com.ditchoom.outcome.NotEncoded] with what it threw (a cancellation is thrown as it is).
 * The memory it was encoded in goes back whatever the outcome: sent, failed, past [policy]'s bound, or cancelled.
 */
suspend inline fun <T> ByteOut.write(
    value: T,
    encoder: Encoder<T>,
    policy: Deadline = writePolicy,
): Outcome<Unit, WriteFailed> {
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
    return if (sent is Failure) Outcome.failed(sendFailed(sent)) else Outcome.Ok
}

/**
 * Puts [value], as [codec] encodes it, into this link's queue: the fast way to send many small messages. Success says that the message is in
 * OUR memory, in its place in the order. It does not say that it was sent: a failure of the send is answered by the next [queue], [write] or
 * [flush], and by nobody when none follows. To know that a message was sent, [write] it, or [flush] after the last one.
 *
 * **When it leaves.** By itself, with no timer and also if nobody ever calls [flush]: once the caller's dispatcher has run what it holds (the
 * end of the turn), all that was queued since leaves in one operating-system call. The first 16 KiB of a turn leave as soon as they are full. A caller
 * with no later turn (`Dispatchers.Unconfined`, no dispatcher) sends at once. [flush], [write] and [SendStream.closeWrite] send it
 * sooner, and a graceful close sends it before it closes.
 *
 * **When it waits.** Once 256 KiB are queued (unless the link was configured otherwise), until 64 KiB are left; [policy] bounds that wait, and a
 * bound that passes there has queued nothing. A value larger than 16 KiB is not queued: it is encoded on a worker and this returns when the link
 * has taken it whole, behind everything queued before it, as a [write] does.
 *
 * [value] is read during the call only and the memory is the link's: there is nothing to free. A small value costs no allocation. When [codec]
 * throws, nothing is queued, the link goes on and the answer is [com.ditchoom.outcome.NotEncoded] with what it threw. A caller cancelled while this waits
 * for room has queued nothing; what was queued is never taken back by a cancellation.
 *
 * A link with no queue of ours in front of it (a QUIC stream, a file) does here what [write] does: the message is with the link when this answers.
 *
 * ```kotlin given="socket: ByteOut, readings: List<Ping>"
 * for (reading in readings) socket.queue(reading, PingCodec).orReturn { return Outcome.failed(it) }
 * socket.flush().orReturn { return Outcome.failed(it) }
 * ```
 */
suspend inline fun <T> ByteOut.queue(
    value: T,
    codec: Codec<T>,
    policy: Deadline = writePolicy,
): Outcome<Unit, WriteFailed> {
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
    return if (done is Failure) Outcome.failed(writeFailed(done)) else Outcome.Ok
}

/**
 * Sends what is [queued][queue] now and waits until the link has taken it. Success says what a [write]'s says, for every message queued before
 * the call; the failure is why one of them was not sent, and every later [queue], [write] and [flush] answers it too. With nothing queued, and on a link with no queue of
 * ours (a QUIC stream, a file), it answers success at once and says nothing about the link.
 *
 * On a file it puts nothing safely on the disk, and neither does [write]: the system has the bytes, so a crash of the app loses nothing, but a
 * power loss may. The file's `sync` is the call for that.
 *
 * It waits until nothing is queued, so also for what other coroutines queue meanwhile. When [policy]'s bound passes, or the caller is
 * cancelled, only the wait ends: what is queued still leaves.
 */
suspend inline fun ByteOut.flush(policy: Deadline = writePolicy): Outcome<Unit, SendFailed> {
    val done = scopedSends.flushed(policy)
    return if (done is Failure) Outcome.failed(sendFailed(done)) else Outcome.Ok
}
