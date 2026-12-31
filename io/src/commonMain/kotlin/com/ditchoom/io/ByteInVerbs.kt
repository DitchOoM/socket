@file:OptIn(ExperimentalContracts::class, InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.NotDecoded
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ReadAtLeastFailed
import com.ditchoom.outcome.ReadEachStopped
import com.ditchoom.outcome.ReadFailed
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.asEnd
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Waits until the link has [atLeast] bytes and runs [block] on all it has, in one piece. They are lent: valid only while
 * [block] runs, so [Lent.copy] what must outlive it. [policy] bounds the wait, never [block], which may suspend; while it
 * runs nothing more is read, and the peer is held back.
 *
 * ```kotlin given="socket: ByteIn"
 * val size = socket.read(atLeast = 4) { readInt() }.orReturn { return Outcome.failed(it) }
 * ```
 *
 * Bytes [block] leaves unread are the next read's, a block that throws included; [Lent.skip] drops them. A block that
 * returns having read none runs again only once there are more, so it may wait for a whole message by leaving its part;
 * when the link ends instead, it runs on them one last time, before the read that answers the [End].
 *
 * The failure is a [ReadAtLeastFailed]: the [End] the link's reads came to, [com.ditchoom.outcome.DeadlinePassed], after which the link can be
 * read again, or [com.ditchoom.outcome.LimitExceeded] where the link reads in place and cannot hold what the block left unread together with the
 * one more byte it waits for (QUIC and WebTransport streams); it is read again with a block that takes more of what it is lent. Bytes fewer than [atLeast] at the end stay for a read that asks for no more. The [End] is [End.Overrun], for
 * good, once blocks have left [maxFrameBytes] and read none of it.
 *
 * @throws ReadInProgress when another read of this link, its block included, is running.
 */
suspend inline fun <R> ByteIn.read(
    policy: Deadline = readPolicy,
    atLeast: Int = 1,
    block: Lent.() -> R,
): Outcome<R, ReadAtLeastFailed> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val reads = scopedReads
    if (reads.turnDue()) reads.giveTurn()
    var taken = reads.takeNow(atLeast)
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
    if (taken is Failure) return Outcome.failed(readFailed(taken))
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
 * ```kotlin given="socket: ByteIn, file: WriteBuffer"
 * val end = socket.readEach { readInto(file) }
 * ```
 *
 * It waits as long as the link is open. With a bounded [policy], a wait longer than that ends the loop too, as [End.Lost]
 * with [com.ditchoom.outcome.LossKind.IdleTimeout]; the link is still open then. A read that failed otherwise (a file's can) ends it as
 * [End.Lost] with that failure as its [cause][End.Lost.cause].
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
 * ```kotlin skip="the codec is the protocol's own"
 * socket.read(MqttCodec) { packet -> dispatch(packet) }.orReturn { why -> return why }
 * ```
 *
 * The failure is a [ReadFailed]: [NotDecoded] for a message [decoder] throws at, which is skipped, so the next [read] goes on after it,
 * [com.ditchoom.outcome.DeadlinePassed] for a wait that was too long, after which the link can be read again, or an [End] when nothing more can be received: [End.Overrun] for a message over [maxFrameBytes], [End.Lost] with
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
): Outcome<R, ReadFailed> where D : Decoder<T>, D : FrameDetector {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val reads = scopedReads
    if (reads.turnDue()) reads.giveTurn()
    var taken = reads.frameNow(decoder, maxFrameBytes)
    if (reads.isNotNow(taken)) taken = reads.frameWaiting(decoder, maxFrameBytes, policy)
    if (taken is Failure) return Outcome.failed(readFramedFailed(taken))
    try {
        @Suppress("UNCHECKED_CAST")
        return Outcome.ok(block(reads.decoded as T))
    } finally {
        reads.frameDone()
    }
}

/**
 * [read] with a [decoder] again and again until one fails, and answers why: the [End] the link came to, as [readEach] does, or
 * [NotDecoded] for a message [decoder] would not have, after which reading can go on.
 *
 * ```kotlin skip="the codec is the protocol's own"
 * while (true) {
 *     when (val why = socket.readEach(MqttCodec) { packet -> dispatch(packet) }) {
 *         is NotDecoded -> log(why) // skipped; the next message is fine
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
): ReadEachStopped where D : Decoder<T>, D : FrameDetector {
    while (true) read(decoder, maxFrameBytes, policy, block).fold({ }, { return if (it is NotDecoded) it else it.asLoopEnd() })
}

/** How a read loop that met this failure ended: the idle bound it passed, or the [End] of what failed. */
@OptIn(ExperimentalSansIoApi::class)
@PublishedApi
internal fun Failure.asLoopEnd(): End = if (this is DeadlinePassed) LinkFailures.idle else asEnd()
