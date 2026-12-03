@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import kotlinx.coroutines.channels.Channel
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A session's datagram inbox is offered to by the demux while the session's end closes it, on other threads. The claim,
 * model checked: once the close has returned and every operation is done, every copy ever offered has been released, by a
 * taker, by an overflow, or by the close or a refused offer, none stranded in a closed inbox. [InboxCheckedBeforeOffer]
 * is the shape that checks "closed" before it enqueues and drains once; it MUST fail.
 */
class WebTransportDatagramInboxLincheckTest {
    private val inbox = DatagramInbox((DatagramQueueBound.of(2) as DatagramQueueBoundOf.Made).bound)
    private val offered = ConcurrentLinkedQueue<DatagramCopy>()
    private val closeDone = AtomicInt(0)

    @Operation
    fun offer(): String {
        val copy = DatagramCopy(BufferFactory.Default.allocate(1))
        offered.add(copy)
        return inbox.offer(copy).name
    }

    @Operation
    fun take(): String =
        when (val taken = inbox.take()) {
            is Taken.Datagram -> {
                taken.copy.release()
                "datagram"
            }
            Taken.Empty -> "empty"
            Taken.Closed -> "closed"
        }

    @Operation
    fun close() {
        inbox.close()
        closeDone.store(1)
    }

    @Validate
    fun nothingOfferedIsStrandedOnceClosed() {
        if (closeDone.load() == 1) {
            check(offered.all { it.isReleased }) { "a copy offered around the close was left unreleased in the closed inbox" }
        }
    }

    @Test
    fun noCopyOfferedAroundTheCloseIsStranded() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(WebTransportDatagramInboxLincheckTest::offer)
                        actor(WebTransportDatagramInboxLincheckTest::offer)
                    }
                    thread { actor(WebTransportDatagramInboxLincheckTest::close) }
                }
            }.threads(2)
            .actorsPerThread(3)
            .iterations(50)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}

/** The inbox as it would be written without cancelling: it checks `closed`, enqueues, and drains once at close. This arm MUST fail. */
class InboxCheckedBeforeOfferLincheckTest {
    private val closed = AtomicInt(0)
    private val queue = Channel<DatagramCopy>(Channel.UNLIMITED)
    private val offered = ConcurrentLinkedQueue<DatagramCopy>()
    private val closeDone = AtomicInt(0)

    @Operation
    fun offer() {
        val copy = DatagramCopy(BufferFactory.Default.allocate(1))
        offered.add(copy)
        if (closed.load() == 1) {
            copy.release()
            return
        }
        queue.trySend(copy)
    }

    @Operation
    fun close() {
        closed.store(1)
        while (true) {
            val result = queue.tryReceive()
            if (!result.isSuccess) break
            result.getOrThrow().release()
        }
        closeDone.store(1)
    }

    @Validate
    fun nothingOfferedIsStrandedOnceClosed() {
        if (closeDone.load() == 1) check(offered.all { it.isReleased }) { "stranded after close" }
    }

    @Test
    fun checkingClosedBeforeTheEnqueueStrandsACopy() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .addCustomScenario {
                    parallel {
                        thread { actor(InboxCheckedBeforeOfferLincheckTest::offer) }
                        thread { actor(InboxCheckedBeforeOfferLincheckTest::close) }
                    }
                }.threads(2)
                .actorsPerThread(1)
                .iterations(1)
                .invocationsPerIteration(1000)
                .check(this::class)
        }
    }
}
