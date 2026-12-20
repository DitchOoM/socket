@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.transport.ExperimentalDatagramApi
import java.net.InetSocketAddress
import java.nio.channels.ClosedChannelException
import java.util.concurrent.atomic.AtomicInteger

/** Where a handed-off datagram goes: the connected peer, or the slot's own destination. */
internal enum class HandedOffTo { Peer, Destination }

/** One datagram waiting for the loop: a private copy of the payload, so the caller's buffer is free the moment the hand-off returns. */
@ExperimentalDatagramApi
internal class HandedOff(
    factory: BufferFactory,
) {
    /** Grown (never shrunk) to the largest datagram this slot has held. */
    var buffer: PlatformBuffer = factory.allocate(MIN_SLOT.bytes)
    var options: DatagramSendOptions = DatagramSendOptions.Default
    var destination: InetSocketAddress = NO_DESTINATION
    var to: HandedOffTo = HandedOffTo.Peer

    private companion object {
        const val MIN_SLOT = 2048
    }
}

/** What a slot names before any datagram has been copied into it, and for a send to the connected peer. */
private val NO_DESTINATION: InetSocketAddress = InetSocketAddress.createUnresolved("0.0.0.0", 0)

/**
 * The way a datagram sent from the Android main thread reaches the socket: not by a system call on the main thread (Android
 * treats even a non-blocking `sendto` there as a violation) but by a copy into a slot of a fixed ring, which the channel's own
 * loop drains by sending each slot's datagram.
 *
 * One producer (the sender, which the datagram contract confines to one coroutine) and one consumer (the loop), so the ring is two
 * counters and no lock. The ring holds [CAPACITY] datagrams: [offer] answers [DatagramSend.Dropped.Full] only when all of them are
 * waiting for the loop. A slot's buffer comes from the injected factory, is reused by every later datagram, and is freed at [close]
 * (by the last call in progress when the loop or the producer is mid-slot), so a send in steady state allocates nothing.
 */
@ExperimentalDatagramApi
internal class MainSendHandOff(
    private val factory: BufferFactory,
    private val loop: ChannelLoop,
    private val sendOne: (HandedOff) -> Unit,
) {
    private val slots = Array(CAPACITY) { HandedOff(factory) }
    private val head = AtomicInteger(0)
    private val tail = AtomicInteger(0)

    /** Every slot touch runs inside this, so a close never frees a buffer that is being copied into or sent from. */
    private val slotCalls = SocketCalls { slots.forEach { it.buffer.freeNativeMemory() } }

    private val drain = Drain()

    /**
     * Copies [payload] (its cursor is put back, so the send does not consume) into the next slot and wakes the loop. Answers
     * [DatagramSend.Sent] once the datagram is queued, [DatagramSend.Dropped.Full] if every slot is waiting, and
     * [DatagramSend.Dropped.Closed] after [close].
     */
    fun offerToPeer(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = offer(payload, options, HandedOffTo.Peer, NO_DESTINATION)

    /** [offerToPeer] for an any-peer send: the datagram goes to [destination]. */
    fun offerTo(
        payload: ReadBuffer,
        options: DatagramSendOptions,
        destination: InetSocketAddress,
    ): DatagramSend = offer(payload, options, HandedOffTo.Destination, destination)

    private fun offer(
        payload: ReadBuffer,
        options: DatagramSendOptions,
        to: HandedOffTo,
        destination: InetSocketAddress,
    ): DatagramSend {
        try {
            slotCalls.during {
                val t = tail.get()
                if (t - head.get() >= CAPACITY) return DatagramSend.Dropped.Full
                val slot = slots[t % CAPACITY]
                val length = payload.remaining()
                if (slot.buffer.capacity < length) {
                    slot.buffer.freeNativeMemory()
                    slot.buffer = factory.allocate(length.bytes)
                }
                val start = payload.position()
                slot.buffer.resetForWrite()
                slot.buffer.write(payload)
                payload.position(start)
                slot.buffer.resetForRead()
                slot.options = options
                slot.to = to
                slot.destination = destination
                tail.set(t + 1)
            }
        } catch (_: ClosedChannelException) {
            return DatagramSend.Dropped.Closed
        }
        loop.submit(drain)
        return DatagramSend.Sent
    }

    /** Any thread, once the channel ends: the slots' buffers are freed now, or by the call in progress. */
    fun close() {
        slotCalls.close()
        loop.submit(drain)
    }

    private inner class Drain : LoopTask() {
        override fun run(loop: ChannelLoop) {
            try {
                slotCalls.during {
                    while (true) {
                        val h = head.get()
                        if (h == tail.get()) return
                        sendOne(slots[h % CAPACITY])
                        head.set(h + 1)
                    }
                }
            } catch (_: ClosedChannelException) {
                // Closed: the slots are freed by the close, and what was waiting is lost with the channel.
            }
        }

        override fun gone(end: LoopStopped) = Unit
    }

    private companion object {
        const val CAPACITY = 32
    }
}
