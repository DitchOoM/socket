package com.ditchoom.socket.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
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
}
