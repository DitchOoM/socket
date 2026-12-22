@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put

/**
 * The send side of one [link], ready to use: [capacity] slots of [slotBytes] bytes in one block of memory from a
 * [BufferFactory], used as a ring. It is the [SendRecords] the link sends from and the [DatagramOutlet] a machine writes into,
 * so a datagram is written once, in place ([buffer], [cut]), or copied once from a core's own buffer ([put]); the link
 * sends it from that block, and nothing is moved afterwards.
 *
 * A pass: write datagrams, call [DatagramLink.send] with the outbox, read what became of each record ([outcome]), then
 * [consume] the ones the link took. Records the link did not take stay, in order, for the next pass. One thread uses an
 * outbox at a time.
 */
@InternalIoApi
class DatagramOutbox private constructor(
    private val link: DatagramLink,
    val capacity: Int,
    val slotBytes: Int,
    private val blocks: Blocks,
) : SendRecords,
    DatagramOutlet {
    /** An outbox with a block of its own from [factory], for as long as it lives. */
    constructor(link: DatagramLink, factory: BufferFactory, capacity: Int, slotBytes: Int) :
        this(link, capacity, slotBytes, Blocks.Own(factory))

    /** An outbox that takes a block of [memory] when a datagram is written and gives it back once none waits ([rest]). */
    internal constructor(link: DatagramLink, memory: HostMemory) :
        this(link, memory.slots.count, memory.slots.bytes, Blocks.Shared(memory))

    private sealed interface Blocks {
        class Own(
            val factory: BufferFactory,
        ) : Blocks

        class Shared(
            val memory: HostMemory,
        ) : Blocks
    }

    init {
        require(capacity >= 1) { "an outbox has at least one slot: $capacity" }
        require(slotBytes >= 1) { "a slot has at least one byte: $slotBytes" }
        require(capacity.toLong() * slotBytes <= Int.MAX_VALUE) { "an outbox of $capacity slots of $slotBytes bytes is over 2 GiB" }
    }

    private var held: SendBlock =
        when (blocks) {
            is Blocks.Own -> SendBlock.Of(blocks.factory.allocate((capacity * slotBytes).bytes))
            is Blocks.Shared -> SendBlock.None
        }

    override val memory: PlatformBuffer
        get() =
            when (val now = held) {
                is SendBlock.Of -> now.memory
                SendBlock.None -> taken()
            }

    private fun taken(): PlatformBuffer =
        when (blocks) {
            is Blocks.Shared ->
                blocks.memory
                    .take()
                    .also { held = it }
                    .memory
            is Blocks.Own -> throw OutboxFreed()
        }

    /** Loop thread, after a send: an outbox with nothing waiting holds no shared block until something is written again. */
    internal fun rest() {
        val now = held
        if (blocks !is Blocks.Shared || pending != 0 || now !is SendBlock.Of) return
        lentAt = NONE
        head = 0
        held = SendBlock.None
        blocks.memory.giveBack(now)
    }

    private val targets = Array(capacity) { PeerKey.Unknown }
    private val sources = Array(capacity) { PeerKey.Unknown }
    private val lengths = IntArray(capacity)

    // SendOptions as the number it holds: an array of them would box each one stored.
    private val options = LongArray(capacity)

    // A record not settled yet stays for the next pass, which is what WouldBlock says: so it is what a slot starts as.
    private val outcomes = Array<RecordOutcome>(capacity) { RecordOutcome.WouldBlock }
    private var head = 0
    private var pending = 0

    /** The first slot's offset of the datagram [buffer] last lent, or -1 when none is lent, and the end it was lent for. */
    private var lentAt = NONE
    private var lentFrom = PeerKey.Unknown

    override val count: Int get() = pending

    /** Whether no slot is free. */
    val isFull: Boolean get() = pending == capacity

    private fun slot(index: Int): Int = (head + index) % capacity

    override fun offset(index: Int): Int = slot(index) * slotBytes

    override fun length(index: Int): Int = lengths[slot(index)]

    override fun segmentSize(index: Int): Int = lengths[slot(index)]

    override fun target(index: Int): PeerKey = targets[slot(index)]

    override fun source(index: Int): PeerKey = sources[slot(index)]

    override fun options(index: Int): SendOptions = SendOptions.fromRaw(options[slot(index)])

    override fun settle(
        index: Int,
        outcome: RecordOutcome,
    ) {
        outcomes[slot(index)] = outcome
    }

    /** What the link settled record [index] as in the last pass; [RecordOutcome.WouldBlock] when it did not reach it. */
    fun outcome(index: Int): RecordOutcome = outcomes[slot(index)]

    /** Where pending record [index] was sent from, as the machine named it. */
    fun sourceOf(index: Int): PeerKey = sources[slot(index)]

    /** The link has consumed the first [taken] pending records: they leave the ring, the rest move up. */
    fun consume(taken: Int) {
        require(taken in 0..pending) { "$taken of $pending pending records" }
        for (i in 0 until taken) outcomes[slot(i)] = RecordOutcome.WouldBlock
        head = (head + taken) % capacity
        pending -= taken
    }

    /** Drops every pending record: the link is gone and will send none of them. */
    fun clear() {
        consume(pending)
        lentAt = NONE
    }

    override fun buffer(from: PeerKey): WriteBuffer {
        val start = ((head + pending) % capacity) * slotBytes
        memory.setLimit(memory.capacity)
        memory.position(start)
        if (isFull) {
            memory.setLimit(start)
            lentAt = NONE
        } else {
            memory.setLimit(start + slotBytes)
            lentAt = start
            lentFrom = from
        }
        return memory
    }

    override fun cut(
        to: PeerKey,
        with: SendOptions,
    ): Put {
        val start = lentAt
        if (start == NONE) return Put.Full
        val length = memory.position() - start
        lentAt = NONE
        if (length <= 0 || length > slotBytes) return Put.Full
        place(to, lentFrom, with, length)
        return Put.Taken
    }

    override fun put(
        to: PeerKey,
        from: PeerKey,
        payload: ReadBuffer,
        with: SendOptions,
    ): Put {
        val length = payload.remaining()
        if (isFull || length <= 0 || length > slotBytes) return Put.Full
        val start = ((head + pending) % capacity) * slotBytes
        memory.setLimit(memory.capacity)
        memory.position(start)
        val before = payload.position()
        memory.write(payload)
        payload.position(before)
        place(to, from, with, length)
        return Put.Taken
    }

    private fun place(
        to: PeerKey,
        from: PeerKey,
        with: SendOptions,
        length: Int,
    ) {
        val at = (head + pending) % capacity
        targets[at] = to
        sources[at] = from
        options[at] = with.raw
        lengths[at] = length
        outcomes[at] = RecordOutcome.WouldBlock
        pending++
        memory.position(0)
        memory.setLimit(memory.capacity)
    }

    override fun maxPayload(
        to: PeerKey,
        from: PeerKey,
    ): PayloadLimit {
        val limit = link.maxPayload(to)
        return limit.fold(known = {
            if (it.inWholeBytes <=
                slotBytes
            ) {
                limit
            } else {
                PayloadLimit.of(slotBytes)
            }
        }, unknown = { PayloadLimit.of(slotBytes) })
    }

    override fun pathEpoch(from: PeerKey): PathEpoch = link.pathEpoch

    /** Frees the block. The outbox is not used afterwards. */
    fun free() {
        val now = held
        held = SendBlock.None
        if (now !is SendBlock.Of) return
        when (blocks) {
            is Blocks.Own -> now.memory.freeNativeMemory()
            is Blocks.Shared -> blocks.memory.giveBack(now)
        }
    }

    private companion object {
        const val NONE = -1
    }
}

/** A [DatagramOutbox] was used after [DatagramOutbox.free]: its caller's mistake. */
internal class OutboxFreed : IllegalStateException()
