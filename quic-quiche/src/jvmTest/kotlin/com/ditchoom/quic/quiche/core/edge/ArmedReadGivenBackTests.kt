package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A read holds no buffer until its bytes are there, and none is left out by a read that never got any. Between the read's call and
 * the loop's run of it the loop is held by a scripted work (a latch, no timing), so each order below is forced: meanwhile the caller
 * is cancelled, the connection is closed, the loop's pass throws and drops what is posted, or the connection has already ended when
 * the read is armed.
 */
class ArmedReadGivenBackTests {
    /** Only the loop serves: a caller that may enter the connection would run its read itself, past the held loop. */
    private val loops = LoopSet(1, clock = realClock, sends = SendRule.ByLoop, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Holds the loop thread until [release]; with [thenThrow] its pass then throws, which ends the connection and drops what is posted. */
    private class HoldTheLoop(
        private val thenThrow: Boolean,
    ) : LoopWork() {
        val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)

        fun release() = release.countDown()

        override fun run(port: LoopPort<LoopWork, ConnEnd>) {
            entered.countDown()
            holdingALoopOnPurpose("the loop's pass is held so the caller leaves before the loop runs the armed read") {
                release.await(30, TimeUnit.SECONDS)
            }
            if (thenThrow) throw IllegalStateException("planted in a pass")
        }

        override fun gone(end: ConnEnd) = Unit
    }

    private enum class Meanwhile { CallerCancelled, ConnectionClosed, PassThrew, CancelledAndClosedAndPassThrew }

    private fun armedThen(meanwhile: Meanwhile) =
        recordedBlocking {
            val tracked = TrackedFactory()
            withCoreServer(realClock, onConnection = { core -> core.public().let { awaitCancellation() } }) { server ->
                withTimeout(60.seconds) {
                    // The loop takes its own memory from the factory of the first connection placed on it: not the counted one.
                    connectCore(realClock, server.port, loops = loops).connection.close(QuicError.NoError)
                    val client = connectCore(realClock, server.port, loops = loops, factory = tracked)
                    val stream = client.connection.openStream()
                    val hold =
                        HoldTheLoop(
                            thenThrow =
                                meanwhile == Meanwhile.PassThrew || meanwhile == Meanwhile.CancelledAndClosedAndPassThrew,
                        )
                    client.loop.port.submit(hold)
                    withContext(Dispatchers.IO) { assertTrue(hold.entered.await(10, TimeUnit.SECONDS), "the loop took the hold") }
                    val before = tracked.live()
                    val reader =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                stream.read(30.seconds) { it.position(it.limit()) }
                            } catch (ended: Exception) {
                                // the connection ended under it, or the caller was cancelled: either way the buffer must be back
                            }
                        }
                    assertEquals(before, tracked.live(), "a read whose bytes are not there holds no buffer")
                    var closing: kotlinx.coroutines.Deferred<*>? = null
                    when (meanwhile) {
                        Meanwhile.CallerCancelled -> reader.cancel()
                        Meanwhile.ConnectionClosed -> closing = async { client.connection.close(QuicError.NoError) }
                        Meanwhile.PassThrew -> Unit
                        Meanwhile.CancelledAndClosedAndPassThrew -> {
                            reader.cancel()
                            closing = async { client.connection.close(QuicError.NoError) }
                        }
                    }
                    hold.release()
                    reader.join()
                    closing?.join()
                    client.connection.close(QuicError.NoError)
                    assertTrue(
                        eventually(within = 10.seconds) { tracked.live() == 0 },
                        "${tracked.live()} buffer(s) of the armed read are out ($meanwhile)",
                    )
                }
            }
        }

    @Test
    fun anArmedReadWhoseCallerIsCancelledBeforeTheLoopRunsItGivesItsBufferBack() = armedThen(Meanwhile.CallerCancelled)

    @Test
    fun anArmedReadWhoseConnectionIsClosedBeforeTheLoopRunsItGivesItsBufferBack() = armedThen(Meanwhile.ConnectionClosed)

    @Test
    fun anArmedReadWhoseLoopPassThrewBeforeRunningItGivesItsBufferBack() = armedThen(Meanwhile.PassThrew)

    @Test
    fun anArmedReadCancelledAndClosedAndDroppedTogetherGivesItsBufferBack() = armedThen(Meanwhile.CancelledAndClosedAndPassThrew)

    @Test
    fun aReadArmedAfterTheConnectionEndedGivesItsBufferBack() =
        recordedBlocking {
            val tracked = TrackedFactory()
            val ended = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { core -> core.public().let { awaitCancellation() } }) { server ->
                withTimeout(60.seconds) {
                    connectCore(realClock, server.port, loops = loops).connection.close(QuicError.NoError)
                    val client = connectCore(realClock, server.port, loops = loops, factory = tracked)
                    val stream = client.connection.openStream()
                    client.connection.close(QuicError.NoError)
                    ended.complete(Unit)
                    try {
                        stream.read(30.seconds) { it.position(it.limit()) }
                    } catch (closed: Exception) {
                        // refused: the end is published
                    }
                    assertTrue(
                        eventually(within = 10.seconds) { tracked.live() == 0 },
                        "${tracked.live()} buffer(s) of a read after the end never went back",
                    )
                }
            }
        }
}
