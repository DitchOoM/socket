package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.LoopWork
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A read takes its buffer on its caller's thread, before its connection runs the op. Between the take and the run the loop is
 * held by a scripted work (a latch, no timing), so each order below is forced: the buffer the read took goes back to the factory
 * that made it when, meanwhile, the caller is cancelled, the connection is closed, the loop's pass throws and drops what is
 * posted, or the connection has already ended when the read is armed. The connection ends last in each: a connection of a counted
 * factory keeps one idle read buffer for its life, so the buffer is back at the factory once the connection has ended.
 */
class ArmedReadGivenBackTests {
    private val loops = LoopSet(1, stack = testNetStack)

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
            withCoreServer(onConnection = { core -> core.public().let { awaitCancellation() } }) { server ->
                withTimeout(60.seconds) {
                    // The loop takes its own memory from the factory of the first connection placed on it: not the counted one.
                    connectCore(server.port, loops = loops).connection.close(QuicError.NoError)
                    val client = connectCore(server.port, loops = loops, factory = tracked)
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
                    assertTrue(tracked.live() > before, "the read took its buffer before the loop could run its op")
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
                    // A connection of a factory of its own keeps the one idle read buffer a withdrawn read gave back for its
                    // next read, and frees it when it ends: a live connection is not where it goes back to the factory.
                    client.connection.close(QuicError.NoError)
                    assertTrue(
                        eventually(within = 10.seconds) { tracked.live() == 0 },
                        "${tracked.live()} buffer(s) of the armed read never went back ($meanwhile)",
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
            withCoreServer(onConnection = { core -> core.public().let { awaitCancellation() } }) { server ->
                withTimeout(60.seconds) {
                    connectCore(server.port, loops = loops).connection.close(QuicError.NoError)
                    val client = connectCore(server.port, loops = loops, factory = tracked)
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
