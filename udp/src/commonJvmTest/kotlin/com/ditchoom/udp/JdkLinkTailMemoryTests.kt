@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.transport.InternalSocketApi
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the JDK link took from the factory for its receive tail is given back: when a larger one replaces it, and on close. */
internal class JdkLinkTailMemoryTests {
    private class Recording : BufferFactory {
        private val leaf = BufferFactory.deterministic()
        val taken = ArrayList<CloseableBuffer>()

        override val allocatesNativeMemory: Boolean get() = leaf.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = leaf.allocate(size, byteOrder).also { taken += it as CloseableBuffer }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = leaf.wrap(array, byteOrder)

        fun live(): Int = taken.count { !it.isFreed }
    }

    private fun receiveOnce(
        receiver: LinkRig,
        sender: LinkRig,
        payload: ByteArray,
    ) {
        sender.queue(receiver.local, payload)
        sender.flush()
        assertEquals(1, receiver.receive(1).size)
    }

    @Test
    fun theTailIsGivenBackWhenALargerOneReplacesItAndOnClose() {
        val recording = Recording()
        val engine = JdkDatagramEngine(recording)
        // One slot per block: the block's only slot is its last, so every pass reads through the tail.
        val small = LinkRig(openOn(engine, specOf(loopback4())), slots = 1, slotBytes = 64)
        val sender = LinkRig(openOn(engine, specOf(loopback4())), slots = 1, slotBytes = 64)
        try {
            receiveOnce(small, sender, ByteArray(10))
            assertEquals(1, recording.taken.size, "the first pass takes a tail")
            assertEquals(1, recording.live())
            // A pass over a block with larger slots needs a larger tail: the smaller one goes back as the larger arrives.
            val large = LinkRig(openOn(engine, specOf(loopback4())), slots = 1, slotBytes = 4096)
            try {
                receiveOnce(large, sender, ByteArray(10))
            } finally {
                large.close()
            }
        } finally {
            small.close()
            sender.close()
        }
        assertTrue(recording.taken.isNotEmpty())
        assertEquals(0, recording.live(), "every buffer the engine took from the factory is freed once its links are closed")
    }

    @Test
    fun aReceiveThatGrowsTheTailFreesTheSmallerOne() {
        val recording = Recording()
        val engine = JdkDatagramEngine(recording)
        val receiver = openOn(engine, specOf(loopback4()))
        val sender = LinkRig(openOn(engine, specOf(loopback4())), slots = 1, slotBytes = 64)
        val first = LinkRig(receiver, slots = 1, slotBytes = 64)
        try {
            receiveOnce(first, sender, ByteArray(10))
            val before = recording.taken.size
            val bigger = DatagramInbox(first.factory, 1, 4096)
            sender.queue(first.local, ByteArray(10))
            sender.flush()
            first.awaitReadable()
            receiver.link.receive(bigger)
            bigger.release()
            bigger.free()
            assertEquals(before + 1, recording.taken.size, "a larger tail was taken")
            assertEquals(1, recording.live(), "the smaller tail was given back when the larger one arrived")
        } finally {
            first.close()
            sender.close()
        }
        assertEquals(0, recording.live())
    }

    /** Garbage-collected buffers, of which it keeps weak references only: what stays reachable is what the link holds. */
    private class Forgetful : BufferFactory {
        private val leaf = BufferFactory.Default
        val taken = ArrayList<WeakReference<PlatformBuffer>>()

        override val allocatesNativeMemory: Boolean get() = leaf.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = leaf.allocate(size, byteOrder).also { taken += WeakReference(it) }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = leaf.wrap(array, byteOrder)
    }

    @Test
    fun anOpenLinkHoldsTheBufferItReadsInto() {
        val factory = Forgetful()
        val engine = JdkDatagramEngine(factory)
        val receiver = LinkRig(openOn(engine, specOf(loopback4())), slots = 1, slotBytes = 64)
        val sender = LinkRig(openOn(engine, specOf(loopback4())), slots = 1, slotBytes = 64)
        try {
            receiveOnce(receiver, sender, ByteArray(10))
            val tail = factory.taken.single()
            // A buffer nobody holds, dropped after the pass: once it is collected, so is every other that nobody holds.
            val dropped = WeakReference(BufferFactory.Default.allocate(64.bytes))
            while (dropped.get() != null) System.gc()
            assertNotNull(tail.get(), "the tail was collected under an open link, which goes on receiving into its memory")
            receiveOnce(receiver, sender, ByteArray(10))
            assertEquals(1, factory.taken.size, "the second pass uses the same tail")
        } finally {
            receiver.close()
            sender.close()
        }
    }
}
