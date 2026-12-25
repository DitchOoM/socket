package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A connect's memory has one owner at a time: the connect until its connection starts, then the connection, whose
 * release on its loop frees it. A connect that fails or is cancelled after the start only ends the connection, so no
 * buffer is freed twice, nor while the loop still sends from it.
 */
class CoreConnectMemoryOwnerTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aConnectCancelledAfterItsConnectionStartedLeavesEachBufferToTheLoopWhichFreesItOnce() =
        recordedBlocking {
            // A peer that never answers: only the cancelled connect can end the connection.
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
                val factory = FreeCountingFactory(BufferPool.io)
                val loopThread = CompletableDeferred<Thread>()
                val cancelled = CountDownLatch(1)
                val connect =
                    launch(Dispatchers.IO) {
                        coreConnect(
                            mismatch = MismatchResponse.Fail,
                            host = Host("127.0.0.1"),
                            port = silent.localPort,
                            identity = Host("localhost"),
                            options = coreTestOptions,
                            factory = factory,
                            api = platformQuicheApi(),
                            deadline = ConnectDeadline.after(60.seconds, realClock.clocks),
                            readPolicy = Deadline.Within(10.seconds),
                            writePolicy = Deadline.Within(10.seconds),
                            wrapIo = { io -> FirstSendHeld(io, loopThread, cancelled) },
                            loops = loops,
                            flight = TEST_FLIGHT,
                        )
                    }
                // The loop sent the first flight: the connection started, and the loop holds its memory. The loop
                // waits in that send until the cancelled connect has returned, so nothing it does can come first.
                val loop = withTimeout(10.seconds) { loopThread.await() }
                connect.cancelAndJoin()
                cancelled.countDown()

                val unfreed = factory.unfreedAfter(10.seconds)
                val buffers = factory.edgeBuffers()
                assertTrue(buffers.isNotEmpty(), "the connect took its memory through the counting factory")
                assertEquals(emptyList(), unfreed.map { it.toString() }, "edge buffers never freed")
                assertEquals(emptyList(), factory.notFreedOnce().map { it.toString() }, "edge buffers not freed exactly once")
                val offLoop =
                    buffers
                        .map { it.firstFreedOn.get() }
                        .filter { it !== loop }
                        .map { it.name }
                        .distinct()
                assertEquals(emptyList(), offLoop, "threads other than the loop ${loop.name} that freed the connection's memory")
            }
        }

    /**
     * Completes [sender] with the thread of the first send, the loop's sending the first flight, and holds that thread
     * after the send until [cancelled] opens.
     */
    private class FirstSendHeld(
        private val inner: DatagramBatchIo,
        private val sender: CompletableDeferred<Thread>,
        private val cancelled: CountDownLatch,
    ) : DatagramBatchIo by inner {
        override fun send(batch: SendBatch): SendBatchResult {
            val sent = inner.send(batch)
            if (sender.complete(Thread.currentThread())) {
                holdingALoopOnPurpose("the loop waits in its first send so nothing it does can come before the cancelled connect returns") {
                    cancelled.await(HOLD_SECONDS, TimeUnit.SECONDS)
                }
            }
            return sent
        }
    }

    private companion object {
        const val HOLD_SECONDS = 10L
    }
}
