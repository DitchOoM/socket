@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.close
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

private val PEER = SocketAddress(IpAddress("192.0.2.20"), Port(51234))

/**
 * Two handles of one shared port ([Lane] with its [Outbox], [PortCore] with its [SharedCounters]): their senders, the port's reader, a
 * receiver and the port's end, each on a thread of its own. Whatever the order: the socket has one send at a time, every datagram answered
 * Sent goes out once and in its sender's order, a slot is never read or written after it was freed and each is freed once, and a receiver
 * that waits is told of what arrived or of the end.
 *
 * [SendsBesideModel] is the control: a handle that sends whatever another is doing. It must fail.
 */
internal abstract class SharedPortLanesModel {
    private val made = AtomicInteger()
    private val freed = AtomicInteger()
    private val afterFree = AtomicInteger()
    private val inside = AtomicInteger()
    private val together = AtomicInteger()
    private val wire = ConcurrentLinkedQueue<Int>()
    private val taken = ConcurrentLinkedQueue<Int>()
    private val asked = AtomicInteger()
    private val told = AtomicInteger()
    private val arrived = AtomicInteger()
    private val got = AtomicInteger()
    private val ended = AtomicBoolean()

    private inner class Slot(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private val gone = AtomicBoolean()
        override val isFreed: Boolean get() = gone.get()

        override fun wrapped(): PlatformBuffer = inner

        override fun resetForWrite() {
            if (gone.get()) afterFree.incrementAndGet()
            inner.resetForWrite()
        }

        override fun get(index: Int): Byte {
            if (gone.get()) afterFree.incrementAndGet()
            return inner[index]
        }

        override fun freeNativeMemory() {
            if (!gone.compareAndSet(false, true)) afterFree.incrementAndGet()
            freed.incrementAndGet()
        }
    }

    private val factory =
        object : BufferFactory by BufferFactory.managed() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer {
                made.incrementAndGet()
                return Slot(BufferFactory.managed().allocate(size, byteOrder))
            }
        }

    protected val socket =
        object : AnyPeerDatagramChannel {
            override val localAddress: SocketAddress get() = PEER
            override val capabilities: DatagramCapabilities get() = DatagramCapabilities.None
            override val maxPayload: ByteCount get() = 8.bytes
            override val delivery: DatagramDelivery get() = DatagramDelivery.Raw
            override val isOpen: Boolean get() = true

            override val inARow = InlineRun()

            override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = DatagramReceipt.Closed()

            override fun send(
                to: SocketAddress,
                payload: ReadBuffer,
                options: DatagramSendOptions,
            ): DatagramSend {
                if (inside.incrementAndGet() != 1) together.incrementAndGet()
                wire.add(payload[0].toInt())
                inside.decrementAndGet()
                return DatagramSend.Sent
            }

            override fun close() = Unit
        }

    private val core = PortCore(socket)
    private val limits = (ShareLimits.of(inboxSlots = 1, outboxSlots = 2, slotBytes = 1.bytes) as ShareLimits.Made.Ok).limits
    private val lanes = Array(2) { Lane(socket, "$it", limits, factory, core) }.also { core.open(it) }
    private val reader = DatagramLender()

    private fun octet(value: Int): PlatformBuffer =
        BufferFactory.managed().allocate(1.bytes).also {
            it.writeByte(value.toByte())
            it.resetForRead()
        }

    protected abstract fun sends(
        lane: AnyPeerDatagramChannel,
        payload: ReadBuffer,
    ): DatagramSend

    private fun two(lane: Int) =
        repeat(2) {
            val id = lane * 10 + it
            if (sends(lanes[lane], octet(id)) == DatagramSend.Sent) taken.add(id)
        }

    @Operation(runOnce = true)
    fun first() = two(0)

    @Operation(runOnce = true)
    fun second() = two(1)

    /** The port's reader: a datagram for the first handle. */
    @Operation(nonParallelGroup = "reader")
    fun arrives() {
        val step =
            reader.lend(octet(1), PEER, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown) { lanes[0].accept(it) }
        check(step == ReceiveStep.Delivered)
        arrived.incrementAndGet()
    }

    private suspend fun oneReceive(): ReceiveStep = lanes[0].receiveStep { got.incrementAndGet() }

    @Operation(nonParallelGroup = "receiver", runOnce = true)
    fun receives() {
        asked.incrementAndGet()
        val receive: suspend () -> ReceiveStep = ::oneReceive
        receive.startCoroutine(
            object : Continuation<ReceiveStep> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<ReceiveStep>) {
                    result.getOrThrow()
                    told.incrementAndGet()
                }
            },
        )
    }

    @Operation(runOnce = true)
    fun closesOne() = lanes[0].close()

    /** The reader is over, as [SharedPort] says it. */
    @Operation(nonParallelGroup = "reader", runOnce = true)
    fun ends() {
        lanes.forEach { it.end(DatagramReceipt.Closed()) }
        core.retire()
        ended.set(true)
    }

    @Validate
    fun everythingWentOnceAndNobodyWaits() {
        check(together.get() == 0) { "two sends at once" }
        check(afterFree.get() == 0) { "a slot was used or freed after it was freed" }
        check(wire.sorted() == taken.sorted()) { "sent $wire of $taken" }
        val (first, second) = wire.partition { it < 10 }
        check(first to second == taken.partition { it < 10 }) { "order: $wire" }
        val owed = ended.get() || arrived.get() > 0
        check(!owed || told.get() == asked.get()) { "a receiver waits: ${told.get()} of ${asked.get()} told" }
        check(!ended.get() || made.get() == freed.get()) { "made ${made.get()}, freed ${freed.get()}" }
    }
}

internal class RealSharedPortLanesModel : SharedPortLanesModel() {
    override fun sends(
        lane: AnyPeerDatagramChannel,
        payload: ReadBuffer,
    ): DatagramSend = lane.send(PEER, payload)
}

internal class SendsBesideModel : SharedPortLanesModel() {
    override fun sends(
        lane: AnyPeerDatagramChannel,
        payload: ReadBuffer,
    ): DatagramSend = socket.send(PEER, payload)
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(4_000)
        // One table for the whole process, with a model of its own: the tool sets a part of it back between two runs, and it then names slots it has not.
        .addGuarantee(forClasses("com.ditchoom.io.chunk.LeaseTable").allMethods().ignore())
        .addCustomScenario {
            parallel {
                thread { actor(SharedPortLanesModel::first) }
                thread { actor(SharedPortLanesModel::second) }
                thread { actor(SharedPortLanesModel::ends) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(SharedPortLanesModel::receives) }
                thread {
                    actor(SharedPortLanesModel::arrives)
                    actor(SharedPortLanesModel::ends)
                }
                thread { actor(SharedPortLanesModel::closesOne) }
            }
        }

class SharedPortLanesLincheckTest {
    @Test
    fun theHandlesShareTheSocketAndTheMemory() = options().check(RealSharedPortLanesModel::class.java)
}

class SendsBesideLincheckTest {
    @Test
    fun aHandleThatSendsBesideAnotherIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(SendsBesideModel::class.java) }.let { }
    }
}
