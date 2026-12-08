package com.ditchoom.socket.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.read
import com.ditchoom.socket.send
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The code an app would test: asks for a greeting and reads the answer, which may arrive in pieces. */
private suspend fun greet(
    socket: ClientSocket,
    name: String,
): Outcome<String> {
    val hello = BufferFactory.Default.allocate(name.length * 3 + 16)
    hello.writeString("hello $name\n")
    hello.resetForRead()
    socket.send(hello).fold({}, { return Outcome.failed(it) })
    return socket.read(atLeast = 3) { it.readString() }
}

@OptIn(InternalSocketApi::class)
class FakeClientSocketTests {
    private fun <R> Outcome<R>.value(): R = fold({ it }, { error("failed: $it") })

    private fun Outcome<*>.failure(): Failure = fold({ error("succeeded: $it") }, { it })

    @Test
    fun theCodeUnderTestReadsWhatWasQueuedAndWhatItSentIsKept() =
        runTest {
            val socket = FakeClientSocket()
            socket.enqueue("hi!")
            assertEquals("hi!", greet(socket, "ada").value())
            assertEquals("hello ada\n", socket.sentText())
            assertEquals("hello ada\n", socket.sentText(), "sent reads more than once")
        }

    @Test
    fun oneEnqueueIsOneChunkAndTheReaderWaitsForTheRest() =
        runTest {
            val socket = FakeClientSocket()
            val answer = async { greet(socket, "ada") }
            socket.enqueue("h")
            socket.enqueue("i")
            socket.enqueue("!")
            assertEquals("hi!", answer.await().value())
        }

    @Test
    fun theEndsAreTheRealOnesAndComeAfterWhatWasQueued() =
        runTest {
            val finished = FakeClientSocket()
            finished.enqueue("ab")
            finished.finish()
            assertEquals("ab", finished.read { it.readString(2) }.value())
            assertEquals<Any>(End.PeerFinished, finished.read { error("more") }.failure())

            val reset = FakeClientSocket()
            reset.reset()
            assertIs<End.PeerReset>(reset.read { error("more") }.failure())
            assertIs<End.PeerReset>(
                reset
                    .send(
                        BufferFactory.Default
                            .allocate(1)
                            .also { it.writeByte(1) }
                            .also { it.resetForRead() },
                    ).failure(),
            )

            for (kind in listOf(LossKind.Other, LossKind.EndUnconfirmed, LossKind.NetworkGone)) {
                val lost = FakeClientSocket()
                lost.lose(kind)
                assertEquals(kind, assertIs<End.Lost>(lost.read { error("more") }.failure()).why)
            }
        }

    @Test
    fun aDeadlineFollowsTheTestsVirtualTime() =
        runTest {
            val socket = FakeClientSocket()
            val read =
                socket.read(
                    com.ditchoom.buffer.flow.ReadPolicy
                        .Bounded(30.seconds),
                ) { error("nothing sent") }
            assertIs<DeadlinePassed>(read.failure())
            assertEquals(30_000L, testScheduler.currentTime)
            socket.enqueue("late")
            assertEquals("late", socket.read { it.readString(4) }.value())
        }

    @Test
    fun aStalledSendWaitsForResumeOrItsDeadline() =
        runTest {
            val socket = FakeClientSocket()
            socket.stallSends()
            val bytes = {
                BufferFactory.Default
                    .allocate(1)
                    .also { it.writeByte(7) }
                    .also { it.resetForRead() }
            }
            assertIs<DeadlinePassed>(socket.send(bytes(), WritePolicy.Bounded(5.seconds)).failure())
            val waiting = async { socket.send(bytes()) }
            testScheduler.runCurrent()
            assertTrue(waiting.isActive)
            socket.resumeSends()
            waiting.await().value()
            assertEquals(1, socket.sent.remaining())
        }

    @Test
    @Suppress("DEPRECATION")
    fun theDeprecatedReadAndWriteWorkToo() =
        runTest {
            val socket = FakeClientSocket()
            socket.enqueue("xy")
            assertEquals("xy", assertIs<ReadResult.Data>(socket.read()).buffer.let { it.readString(it.remaining()) })
            socket.write(
                BufferFactory.Default
                    .allocate(1)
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
            .allocate(1)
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
                val socket = FakeClientSocket()
                socket.enqueue("par") // a message of 10 bytes, cut after 3
                socket.lose(kind)
                assertEquals(kind, assertIs<End.Lost>(socket.read(atLeast = 10) { error("whole") }.failure()).why)
                assertEquals(kind, assertIs<End.Lost>(socket.send(oneByte()).failure()).why)
                assertEquals("par", socket.read { it.readString() }.value(), "the cut part stays for a read that asks for less")
            }
        }

    @Test
    fun aStalledNetworkDeliversNothingUntilResumedAndLaterBytesStillArrive() =
        runTest {
            val socket = FakeClientSocket()
            socket.enqueue("a")
            socket.stallReads()
            socket.enqueue("b")
            assertEquals("a", socket.read { it.readString() }.value())
            assertIs<DeadlinePassed>(socket.read(ReadPolicy.Bounded(5.seconds)) { error("stalled") }.failure())
            assertEquals(5_000L, testScheduler.currentTime)
            val waiting = async { socket.read { it.readString() } }
            testScheduler.runCurrent()
            assertTrue(waiting.isActive)
            socket.resumeReads()
            assertEquals("b", waiting.await().value())
        }

    @Test
    fun aSendCutShortByItsDeadlineHasPartlyGoneAndADropEndsAStalledSend() =
        runTest {
            val socket = FakeClientSocket()
            socket.stallSends(afterBytes = 2)
            val four =
                BufferFactory.Default
                    .allocate(4)
                    .also { it.writeInt(1) }
                    .also { it.resetForRead() }
            assertIs<DeadlinePassed>(socket.send(four, WritePolicy.Bounded(5.seconds)).failure())
            assertEquals(2, socket.sent.remaining())

            val dropped = FakeClientSocket()
            dropped.stallSends()
            val waiting = async { dropped.send(oneByte()) }
            testScheduler.runCurrent()
            dropped.lose(LossKind.NetworkGone)
            assertEquals(LossKind.NetworkGone, assertIs<End.Lost>(waiting.await().failure()).why)
        }

    @Test
    fun ourOwnCloseEndsAPendingReadOrSendAsItDoesOnARealSocket() =
        runTest {
            val reading = FakeClientSocket()
            val read = async { reading.read { error("nothing") } }
            testScheduler.runCurrent()
            reading.close()
            assertIs<End.WeClosed>(read.await().failure())

            val sending = FakeClientSocket()
            sending.stallSends()
            val send = async { sending.send(oneByte()) }
            testScheduler.runCurrent()
            sending.close()
            assertIs<End.WeClosed>(send.await().failure())
        }
}
