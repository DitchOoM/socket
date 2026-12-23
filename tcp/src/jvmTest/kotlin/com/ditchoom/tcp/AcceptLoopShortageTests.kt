@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.channels.ClosedChannelException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The JVM listener's accept loop through a shortage, on the configuration's clock. What the accept answers is scripted at the loop's
 * seam (no descriptor is exhausted). The test runs on one thread: the clock can only be moved once the loop has suspended in its pause,
 * so a pause that held the thread would hang it.
 */
class AcceptLoopShortageTests {
    private val clock = ControlledClock()
    private val told = mutableListOf<String>()
    private val endedBy = mutableListOf<Throwable>()
    private var closedBound = 0

    private fun loop() =
        AcceptLoop(
            pause = AcceptPause(Clocks(clock, Clocks.System.wall)),
            told = { told += it.message.orEmpty() },
            endedBy = { endedBy += it },
            closeBound = { closedBound++ },
        )

    /** Answers one scripted result per accept; once they are gone the listener is closed. */
    private fun script(vararg answers: Any): suspend () -> Found<String> {
        val rest = answers.toMutableList()
        return {
            if (rest.isEmpty()) throw ClosedChannelException()
            when (val next = rest.removeAt(0)) {
                is IOException -> throw next
                else -> Found.Connection(next as String)
            }
        }
    }

    private val fewMs = { n: Int -> n.milliseconds }

    /** Returns once the loop sleeps until [ms]; a wait that never comes (a wrong pause) fails the test instead of hanging it. */
    private suspend fun sleepsUntil(ms: Int) = withTimeout(HANG_GUARD) { clock.awaitSleepUntil(fewMs(ms)) }

    private companion object {
        val HANG_GUARD = 30.seconds
    }

    @Test
    fun aShortagePassesWithAGrowingPauseThatAConnectionResets() =
        runBlocking {
            val delivered = mutableListOf<String>()
            val flow =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    loop().run(
                        isListening = { true },
                        accept =
                            script(
                                IOException("Too many open files"),
                                IOException("Too many open files in system"),
                                "a",
                                IOException("Cannot allocate memory"),
                                "b",
                            ),
                        deliver = { delivered += it },
                    )
                }
            // 10 ms after the first refusal, 20 ms after the second: the pause doubles while it lasts.
            sleepsUntil(10)
            assertEquals(emptyList(), delivered)
            clock.advance(fewMs(10))
            sleepsUntil(30)
            clock.advance(fewMs(20))
            // "a" got through: the next refusal waits the first pause again, not 40 ms.
            sleepsUntil(40)
            assertEquals(listOf("a"), delivered)
            clock.advance(fewMs(10))
            withTimeout(HANG_GUARD) { flow.join() }
            assertEquals(listOf("a", "b"), delivered)
            assertEquals(listOf(10L, 30L, 40L), clock.slept.map { it / 1_000_000 })
            assertEquals(3, told.size, "each refusal was told to the observer: $told")
            assertEquals(0, closedBound)
        }

    @Test
    fun aDroppedConnectionIsToldAndTheListenerGoesOnAtOnce() =
        runBlocking {
            val delivered = mutableListOf<String>()
            loop().run(
                isListening = { true },
                accept = script(IOException("Software caused connection abort"), IOException("Operation not permitted"), "a"),
                deliver = { delivered += it },
            )
            assertEquals(listOf("a"), delivered)
            assertEquals(2, told.size)
            assertTrue(clock.slept.isEmpty(), "a dropped connection waited: ${clock.slept}")
        }

    @Test
    fun aFailureWithNoNameIsToldWithItsTextAndWaitsTheGrowingPauseAndTheListenerGoesOn() =
        runBlocking {
            val delivered = mutableListOf<String>()
            val flow =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    // A shortage worded in another language, and a refusal nobody named: neither ends the listener
                    loop().run(
                        isListening = { true },
                        accept = script(IOException("Zu viele offene Dateien"), IOException("Bad file descriptor"), "a"),
                        deliver = { delivered += it },
                    )
                }
            sleepsUntil(10)
            clock.advance(fewMs(10))
            sleepsUntil(30)
            clock.advance(fewMs(20))
            withTimeout(HANG_GUARD) { flow.join() }
            assertEquals(listOf("a"), delivered)
            assertEquals(listOf("Zu viele offene Dateien", "Bad file descriptor"), told)
            assertEquals(listOf(10L, 30L), clock.slept.map { it / 1_000_000 }, "the pause grows as a shortage's does")
            assertEquals(0, closedBound)
        }

    @Test
    fun aCollectorCancelledDuringThePauseClosesTheListenerOnce() =
        runBlocking {
            val flow =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    loop().run(isListening = { true }, accept = script(IOException("Too many open files"), "never"), deliver = { })
                }
            sleepsUntil(10)
            flow.cancel()
            withTimeout(HANG_GUARD) { flow.join() }
            assertEquals(1, closedBound)
        }

    /** What ends the accepting is told before the flow fails with it; a refusal, which does not end it, is not told as an end. */
    @Test
    fun anAcceptThatThrowsWhatIsNoRefusalIsToldAndTheFlowFailsWithIt() =
        runBlocking {
            val broken = InternalError("a file of the JDK's could not be opened")
            val thrown =
                runCatching {
                    loop().run<String>(
                        isListening = { true },
                        accept = {
                            if (told.isEmpty()) throw IOException("Connection aborted")
                            throw broken
                        },
                        deliver = { },
                    )
                }.exceptionOrNull()
            assertSame(broken, thrown)
            assertEquals(listOf("Connection aborted"), told)
            assertEquals(listOf<Throwable>(broken), endedBy)
            assertEquals(0, closedBound)
        }
}
