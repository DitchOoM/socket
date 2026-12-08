@file:OptIn(ExperimentalContracts::class, InternalSocketApi::class)

package com.ditchoom.socket

import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Waits for the link's next bytes and runs [block] on them. They are lent: valid only while [block] runs, so [Lent.copy]
 * what must outlive it. Bytes [block] leaves unread are dropped; [readKeeping] keeps them. [policy] bounds the wait, never
 * [block], which may suspend; while it runs nothing more is read, and the peer is held back.
 *
 * ```
 * val size = socket.read { it.readInt() }.orReturn { why -> return why }
 * ```
 *
 * With no bytes, the failure is the [End] the link's reads came to, or [com.ditchoom.outcome.DeadlinePassed], after which
 * the link can be read again.
 *
 * @throws ReadInProgress when another read of this link, its block included, is running.
 */
suspend inline fun <R> ByteIn.read(
    policy: ReadPolicy = readPolicy,
    block: (Lent) -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val reads = scopedReads
    var taken = reads.takeNow(1)
    if (reads.isNotNow(taken)) taken = reads.takeWaiting(policy, 1)
    if (taken is Failure) return Outcome.failed(taken)
    try {
        return Outcome.ok(block(reads.lent))
    } finally {
        reads.readDone()
    }
}

/**
 * [read], but the bytes [block] leaves unread are the next read's. [block] runs once the link has [atLeast] bytes in one
 * piece, so a parser that met part of a message leaves it and asks for more:
 *
 * ```
 * socket.readKeeping(atLeast = 4) { bytes -> bytes.readInt() }
 * ```
 *
 * When the link ends with fewer than [atLeast], the failure is that [End], and what is kept stays for a read that asks
 * for no more.
 *
 * @throws ReadInProgress when another read of this link, its block included, is running.
 */
suspend inline fun <R> ByteIn.readKeeping(
    atLeast: Int = 1,
    policy: ReadPolicy = readPolicy,
    block: (Lent) -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val reads = scopedReads
    var taken = reads.takeNow(atLeast)
    if (reads.isNotNow(taken)) taken = reads.takeWaiting(policy, atLeast)
    if (taken is Failure) return Outcome.failed(taken)
    try {
        return Outcome.ok(block(reads.lent))
    } finally {
        reads.readKept()
    }
}

/**
 * [read] again and again until the link ends, and answers how it did. A wait longer than [ByteIn.readPolicy] allows ends
 * the loop too, as [End.Lost] with [com.ditchoom.outcome.LossKind.IdleTimeout]; the link is still open then.
 *
 * ```
 * val end = socket.readEach { bytes -> bytes.readInto(file) }
 * ```
 */
suspend inline fun ByteIn.readEach(block: (Lent) -> Unit): End {
    while (true) read(block = block).fold({ }, { return it.asLoopEnd() })
}

/**
 * Waits for the link's next whole message, as [decoder] finds its end, decodes it in place and runs [block] on it. A value
 * that is a view of the message's bytes is valid only while [block] runs. What came after the message is the next read's.
 *
 * ```
 * socket.receive(MqttCodec) { packet -> dispatch(packet) }.orReturn { why -> return why }
 * ```
 *
 * The failure is [End.Overrun] for a message over [maxFrameBytes], and [End.Truncated] when the peer finished inside one.
 * What [decoder] throws is thrown unchanged, its message skipped.
 *
 * @throws ReadInProgress when another read of this link, its block included, is running.
 * @throws DecoderFindsNoFrames when [decoder] cannot tell where a message ends.
 */
suspend inline fun <T, D, R> ByteIn.receive(
    decoder: D,
    maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    policy: ReadPolicy = readPolicy,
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

/** [receive] again and again until the link ends, and answers how it did, as [readEach] does. */
suspend inline fun <T, D> ByteIn.receiveEach(
    decoder: D,
    maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    block: (T) -> Unit,
): End where D : Decoder<T>, D : FrameDetector {
    while (true) receive(decoder, maxFrameBytes, block = block).fold({ }, { return it.asLoopEnd() })
}

/** How a read loop that met this failure ended: its [End], or the idle bound it passed. */
@PublishedApi
internal fun Failure.asLoopEnd(): End = if (this is End) this else LinkFailures.idle
