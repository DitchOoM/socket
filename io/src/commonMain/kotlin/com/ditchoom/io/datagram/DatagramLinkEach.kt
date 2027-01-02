@file:OptIn(ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.datagram

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.jvm.JvmInline

/*
 * Helpers so that a link of one's own never handles offsets or slots: [SendRecords.sendEach] walks what is to be sent and takes an
 * outcome for each, [ReceiveRecords.receiveEach] puts one arrival after another into the next free slot. Both are inline: the lambda
 * is not allocated, and a pass allocates nothing for a pass that sent or got up to 64 records.
 */

private const val CACHED_COUNTS = 64
private val tooks: Array<SendResult.Took> = Array(CACHED_COUNTS) { SendResult.Took(it) }
private val gots: Array<ReceiveResult.Got> = Array(CACHED_COUNTS) { ReceiveResult.Got(it) }
private val backlogs: Array<ReceiveResult.Backlog> = Array(CACHED_COUNTS) { ReceiveResult.Backlog(it) }

/**
 * Walks the records of this pass in order and asks [send] for each what became of it: [send] is given the [memory] block, the
 * record's [offset] and [length] in it, and where it goes ([target], [PeerKey.Unknown] on a connected link). The record is settled
 * with the answer. The walk stops after the first [RecordOutcome.WouldBlock] or [RecordOutcome.NoBuffers], which stays, with every
 * record after it, for the next pass; so stopping "rightly at the first no room" is not the link's to remember. A
 * [RecordOutcome.Refused] record is consumed and the walk goes on.
 *
 * Returns what to answer [DatagramLink.send] with.
 */
@EngineApi
inline fun SendRecords.sendEach(send: (memory: PlatformBuffer, offset: Int, length: Int, target: PeerKey) -> RecordOutcome): SendResult {
    var consumed = 0
    while (consumed < count) {
        val outcome = send(memory, offset(consumed), length(consumed), target(consumed))
        settle(consumed, outcome)
        if (outcome === RecordOutcome.WouldBlock || outcome === RecordOutcome.NoBuffers) break
        consumed++
    }
    return tookOf(consumed)
}

/** The answer of a send pass that consumed [count] records. Shared for the small counts, so an ordinary pass allocates nothing. */
@PublishedApi
internal fun tookOf(count: Int): SendResult.Took = if (count < CACHED_COUNTS) tooks[count] else SendResult.Took(count)

/** What one call of [ReceiveRecords.receiveEach]'s block found. Made by [got], [tooLarge] or `nothing`; never allocates. */
@EngineApi
@JvmInline
value class Arrival
    @PublishedApi
    internal constructor(
        @PublishedApi internal val code: Int,
    ) {
        @EngineApi
        companion object {
            /** Nothing more waits now. */
            val Nothing: Arrival = Arrival(0)

            /** A datagram was put in the slot. Made by [ReceiveRecords.got]. */
            @PublishedApi
            internal val Got: Arrival = Arrival(1)

            /** A datagram was larger than the slot and was dropped. Made by [ReceiveRecords.tooLarge]. */
            @PublishedApi
            internal val Dropped: Arrival = Arrival(2)
        }
    }

/**
 * Puts arrivals into the next free slots, one call of [arrive] for each, until [arrive] says [Arrival.Nothing] or the slots are used.
 * [arrive] is given the slot's [index], the [memory] block, the slot's [offset] in it and [room] (the slot's size): it writes the
 * datagram at [offset] without moving the buffer's position or limit, then answers [got] with its length and sender, or
 * [tooLarge] (the datagram did not fit [room]: dropped and counted, not cut), or [Arrival.Nothing].
 *
 * Returns what to answer [DatagramLink.receive] with: [ReceiveResult.Empty] when nothing came, [ReceiveResult.Got] when some did,
 * and [ReceiveResult.Backlog] when every slot was used, so that more may wait.
 */
@EngineApi
inline fun ReceiveRecords.receiveEach(arrive: (index: Int, memory: PlatformBuffer, offset: Int, room: Int) -> Arrival): ReceiveResult {
    var filled = 0
    var dropped = 0
    while (filled + dropped < capacity) {
        val arrival = arrive(filled, memory, filled * slotBytes, slotBytes)
        if (arrival == Arrival.Nothing) break
        if (arrival == Arrival.Dropped) dropped++ else filled++
    }
    return receivedOf(filled, filled + dropped == capacity)
}

/** The answer of a receive pass that filled [filled] slots; [full] when every slot was used (or dropped), so more may wait. */
@PublishedApi
internal fun ReceiveRecords.receivedOf(
    filled: Int,
    full: Boolean,
): ReceiveResult =
    when {
        full -> if (filled < CACHED_COUNTS) backlogs[filled] else ReceiveResult.Backlog(filled)
        filled == 0 -> ReceiveResult.Empty
        else -> if (filled < CACHED_COUNTS) gots[filled] else ReceiveResult.Got(filled)
    }

/** The datagram of [length] bytes that [ReceiveRecords.receiveEach] was asked for is at the slot [index]'s [offset], from [from]. */
@EngineApi
fun ReceiveRecords.got(
    index: Int,
    offset: Int,
    length: Int,
    from: PeerKey,
): Arrival {
    fill(index, offset, length)
    from(index, from.family, from.port, from.hi, from.lo, from.scope)
    return Arrival.Got
}

/** The datagram from [from] was larger than a slot: counted as truncated and dropped, not cut. */
@EngineApi
fun ReceiveRecords.tooLarge(from: PeerKey): Arrival {
    truncated(from)
    return Arrival.Dropped
}
