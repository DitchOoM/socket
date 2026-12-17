package com.ditchoom.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TcpConnection
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The code an app would test: asks for a greeting and reads the answer, which may arrive in pieces. */
private suspend fun greet(
    socket: TcpConnection,
    name: String,
): Outcome<String> {
    val hello = BufferFactory.Default.allocate((name.length * 3 + 16).bytes)
    hello.writeText("hello $name\n")
    hello.resetForRead()
    socket.write(hello).fold({}, { return Outcome.failed(it) })
    return socket.read(atLeast = 3) { readString() }
}

@OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)
class FakeTcpConnectionTests {
    private fun <R> Outcome<R>.value(): R = fold({ it }, { error("failed: $it") })

    private fun Outcome<*>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    @Test
    fun theCodeUnderTestReadsWhatWasQueuedAndWhatItSentIsKept() =
        runTest {
            val socket = FakeTcpConnection()
            socket.enqueue("hi!")
            assertEquals("hi!", greet(socket, "ada").value())
            assertEquals("hello ada\n", socket.sentText())
            assertEquals("hello ada\n", socket.sentText(), "sent reads more than once")
        }

    @Test
    fun oneEnqueueIsOneChunkAndTheReaderWaitsForTheRest() =
        runTest {
            val socket = FakeTcpConnection()
            val answer = async { greet(socket, "ada") }
            socket.enqueue("h")
            socket.enqueue("i")
            socket.enqueue("!")
            assertEquals("hi!", answer.await().value())
        }

    @Test
    fun theEndsAreTheRealOnesAndComeAfterWhatWasQueued() =
        runTest {
            val finished = FakeTcpConnection()
            finished.enqueue("ab")
            finished.finish()
            assertEquals("ab", finished.read { readString(2) }.value())
            assertEquals<Any>(End.PeerFinished, finished.read { error("more") }.failure())

            val reset = FakeTcpConnection()
            reset.reset()
            assertIs<End.PeerReset>(reset.read { error("more") }.failure())
            assertIs<End.PeerReset>(
                reset
                    .write(
                        BufferFactory.Default
                            .allocate(1.bytes)
                            .also { it.writeByte(1) }
                            .also { it.resetForRead() },
                    ).failure(),
            )

            for (kind in listOf(LossKind.Other, LossKind.EndUnconfirmed, LossKind.NetworkGone)) {
                val lost = FakeTcpConnection()
                lost.lose(kind)
                assertEquals(kind, assertIs<End.Lost>(lost.read { error("more") }.failure()).why)
            }
        }

    @Test
    fun aDeadlineFollowsTheTestsVirtualTime() =
        runTest {
            val socket = FakeTcpConnection(Deadline.UntilClosed, Deadline.UntilClosed, testScheduler.virtualClocks())
            val read =
                socket.read(
                    com.ditchoom.io.Deadline
                        .Within(30.seconds),
                ) { error("nothing sent") }
            assertIs<DeadlinePassed>(read.failure())
            assertEquals(30_000L, testScheduler.currentTime)
            socket.enqueue("late")
            assertEquals("late", socket.read { readString(4) }.value())
        }

    @Test
    fun aStalledSendWaitsForResumeOrItsDeadline() =
        runTest {
            val socket = FakeTcpConnection()
            socket.stallSends()
            val bytes = {
                BufferFactory.Default
                    .allocate(1.bytes)
                    .also { it.writeByte(7) }
                    .also { it.resetForRead() }
            }
            assertIs<DeadlinePassed>(socket.write(bytes(), Deadline.Within(5.seconds)).failure())
            val waiting = async { socket.write(bytes()) }
            testScheduler.runCurrent()
            assertTrue(waiting.isActive)
            socket.resumeSends()
            waiting.await().value()
            assertEquals(1, socket.sent.remaining())
        }

    @Test
    fun aWriteWithADeadlineWorks() =
        runTest {
            val socket = FakeTcpConnection()
            socket.writeAvailable(
                BufferFactory.Default
                    .allocate(1.bytes)
                    .also { it.writeByte(65) }
                    .also { it.resetForRead() },
                1.seconds,
            )
            assertEquals("A", socket.sentText())
            socket.close()
            assertTrue(!socket.isOpen)
        }

    private fun oneByte() =
        BufferFactory.Default
            .allocate(1.bytes)
            .also { it.writeByte(7) }
            .also { it.resetForRead() }

    @Test
    fun theNetworkDropsAfterWhatWasQueuedWhateverTheKindAndSendsSeeTheSameEnd() =
        runTest {
            val kinds =
                listOf(
                    LossKind.NetworkGone,
                    LossKind.Other,
                    LossKind.EndUnconfirmed,
                    LossKind.IdleTimeout,
                    LossKind.KeepAliveUnanswered,
                    LossKind.StatelessReset,
                )
            for (kind in kinds) {
                val socket = FakeTcpConnection()
                socket.enqueue("par") // a message of 10 bytes, cut after 3
                socket.lose(kind)
                assertEquals(kind, assertIs<End.Lost>(socket.read(atLeast = 10) { error("whole") }.failure()).why)
                assertEquals(kind, assertIs<End.Lost>(socket.write(oneByte()).failure()).why)
                assertEquals("par", socket.read { readString() }.value(), "the cut part stays for a read that asks for less")
            }
        }

    @Test
    fun aStalledNetworkDeliversNothingUntilResumedAndLaterBytesStillArrive() =
        runTest {
            val socket = FakeTcpConnection(Deadline.UntilClosed, Deadline.UntilClosed, testScheduler.virtualClocks())
            // A read's deadline is what is left of it on the fake's clock: the process's own took 3 ms off the 5 s (run 49480254069).
            socket.enqueue("a")
            socket.stallReads()
            socket.enqueue("b")
            assertEquals("a", socket.read { readString() }.value())
            assertIs<DeadlinePassed>(socket.read(Deadline.Within(5.seconds)) { error("stalled") }.failure())
            assertEquals(5_000L, testScheduler.currentTime)
            val waiting = async { socket.read { readString() } }
            testScheduler.runCurrent()
            assertTrue(waiting.isActive)
            socket.resumeReads()
            assertEquals("b", waiting.await().value())
        }

    @Test
    fun aSendCutShortByItsDeadlineHasPartlyGoneAndADropEndsAStalledSend() =
        runTest {
            val socket = FakeTcpConnection()
            socket.stallSends(afterBytes = 2.bytes)
            val four =
                BufferFactory.Default
                    .allocate(4.bytes)
                    .also { it.writeInt(1) }
                    .also { it.resetForRead() }
            assertIs<DeadlinePassed>(socket.write(four, Deadline.Within(5.seconds)).failure())
            assertEquals(2, socket.sent.remaining())

            val dropped = FakeTcpConnection()
            dropped.stallSends()
            val waiting = async { dropped.write(oneByte()) }
            testScheduler.runCurrent()
            dropped.lose(LossKind.NetworkGone)
            assertEquals(LossKind.NetworkGone, assertIs<End.Lost>(waiting.await().failure()).why)
        }

    @Test
    fun ourOwnCloseEndsAPendingReadOrSendAsItDoesOnARealSocket() =
        runTest {
            val reading = FakeTcpConnection()
            val read = async { reading.read { error("nothing") } }
            testScheduler.runCurrent()
            reading.close()
            assertIs<End.WeClosed>(read.await().failure())

            val sending = FakeTcpConnection()
            sending.stallSends()
            val send = async { sending.write(oneByte()) }
            testScheduler.runCurrent()
            sending.close()
            assertIs<End.WeClosed>(send.await().failure())
        }
}
