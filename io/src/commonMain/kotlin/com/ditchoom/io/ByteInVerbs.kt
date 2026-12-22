@file:OptIn(ExperimentalContracts::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Waits until the link has [atLeast] bytes and runs [block] on all it has, in one piece. They are lent: valid only while
 * [block] runs, so [Lent.copy] what must outlive it. [policy] bounds the wait, never [block], which may suspend; while it
 * runs nothing more is read, and the peer is held back.
 *
 * ```
 * val size = socket.read(atLeast = 4) { readInt() }.orReturn { why -> return why }
 * ```
 *
 * Bytes [block] leaves unread are the next read's, a block that throws included; [Lent.skip] drops them. A block that
 * returns having read none runs again only once there are more, so it may wait for a whole message by leaving its part;
 * when the link ends instead, it runs on them one last time, before the read that answers the [End].
 *
 * The failure is the [End] the link's reads came to, or [com.ditchoom.outcome.DeadlinePassed], after which the link can be
 * read again. Bytes fewer than [atLeast] at the end stay for a read that asks for no more. The [End] is [End.Overrun], for
 * good, once blocks have left [maxFrameBytes] and read none of it.
 *
 * @throws ReadInProgress when another read of this link, its block included, is running.
 */
suspend inline fun <R> ByteIn.read(
    policy: Deadline = readPolicy,
    atLeast: Int = 1,
    block: Lent.() -> R,
): Outcome<R> = readOrWait(policy, atLeast, onWait = {}, block)

/**
 * [read], telling [onWait] (once, and only if the bytes are not there yet) just before it waits for them. How a pump gives back what it
 * would hold across the wait, then takes it again in [block].
 */
@InternalIoApi
suspend inline fun <R> ByteIn.readOrWait(
    policy: Deadline,
    atLeast: Int,
    onWait: () -> Unit,
    block: Lent.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val reads = scopedReads
    var taken = reads.takeNow(atLeast)
    if (reads.isNotNow(taken)) onWait()
    while (reads.isNotNow(taken)) {
        // The wait is a tail call in the link, so the continuation this read already has serves it; the landing is here.
        val answer =
            try {
                reads.takeWaiting(policy, atLeast)
            } catch (thrown: Throwable) {
                reads.waitThrew(thrown)
            }
        taken = reads.landed(answer, atLeast)
    }
    if (taken is Failure) return Outcome.failed(taken)
    try {
        return Outcome.ok(reads.lent.block())
    } catch (thrown: Throwable) {
        reads.blockThrew()
        throw thrown
    } finally {
        reads.readDone()
    }
}

/**
 * [read] again and again until the link ends, and answers how it did.
 *
 * ```
 * val end = socket.readEach { readInto(file) }
 * ```
 *
 * It waits as long as the link is open. With a bounded [policy], a wait longer than that ends the loop too, as [End.Lost]
 * with [com.ditchoom.outcome.LossKind.IdleTimeout]; the link is still open then.
 */
suspend inline fun ByteIn.readEach(
    policy: Deadline = Deadline.UntilClosed,
    block: Lent.() -> Unit,
): End {
    while (true) read(policy, block = block).fold({ }, { return it.asLoopEnd() })
}

/**
 * Waits for the link's next whole message, as [decoder] finds its end, decodes it in place and runs [block] on it. A value
 * that is a view of the message's bytes is valid only while [block] runs. What came after the message is the next read's.
 *
 * ```
 * socket.receive(MqttCodec) { packet -> dispatch(packet) }.orReturn { why -> return why }
 * ```
 *
 * The failure is [DecodeRejected] for a message [decoder] throws at: it is skipped, and the next [receive] goes on after it.
 * It is an [End] when nothing more can be received: [End.Overrun] for a message over [maxFrameBytes], [End.Lost] with
 * [com.ditchoom.outcome.LossKind.MessageBoundary] for one whose end [decoder] cannot find, after either of which every
 * read of this link answers the same, though it stays open to sends; and [End.Truncated] when the peer finished inside one.
 *
 * @throws ReadInProgress when another read of this link, its block included, is running.
 * @throws DecoderFindsNoFrames when [decoder] cannot tell where a message ends.
 */
suspend inline fun <T, D, R> ByteIn.read(
    decoder: D,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    policy: Deadline = readPolicy,
    block: (T) -> R,
): Outcome<R> where D : Decoder<T>, D : FrameDetector {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val reads = scopedReads
    var taken = reads.frameNow(decoder, maxFrameBytes)
    if (reads.isNotNow(taken)) taken = reads.frameWaiting(decoder, maxFrameBytes, policy)
    if (taken is Failure) return Outcome.failed(taken)
    try {
        @Suppress("UNCHECKED_CAST")
        return Outcome.ok(block(reads.decoded as T))
    } finally {
        reads.frameDone()
    }
}

/**
 * [receive] again and again until one fails, and answers why: the [End] the link came to, as [readEach] does, or
 * [DecodeRejected] for a message [decoder] would not have, after which receiving can go on.
 *
 * ```
 * while (true) {
 *     when (val why = socket.receiveEach(MqttCodec) { packet -> dispatch(packet) }) {
 *         is DecodeRejected -> log(why) // skipped; the next message is fine
 *         else -> return why
 *     }
 * }
 * ```
 */
suspend inline fun <T, D> ByteIn.readEach(
    decoder: D,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    policy: Deadline = Deadline.UntilClosed,
    block: (T) -> Unit,
): Failure where D : Decoder<T>, D : FrameDetector {
    while (true) read(decoder, maxFrameBytes, policy, block).fold({ }, { return if (it is DecodeRejected) it else it.asLoopEnd() })
}

/** How a read loop that met this failure ended: its [End], or the idle bound it passed. */
@PublishedApi
internal fun Failure.asLoopEnd(): End = if (this is End) this else LinkFailures.idle
