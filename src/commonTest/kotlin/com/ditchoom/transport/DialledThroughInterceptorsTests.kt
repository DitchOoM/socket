@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** What a dial opened reaches its caller or is released, whatever an interceptor around it does. */
class DialledThroughInterceptorsTests {
    private class Socket {
        var closes = 0
    }

    private val opened = ArrayList<Socket>()
    private val call = OpenCall(OpenKind.Dial, OpenTarget.Named("dial"), ReplaySafety.Safe)

    /** One dial, whose closes run on the test's own thread. */
    private suspend fun TestScope.dialled(
        interceptor: Interceptor,
        releases: Releases = Releases(StandardTestDispatcher(testScheduler), Watch.Off),
        close: suspend (Socket) -> Unit = { it.closes++ },
        connects: suspend (number: Int) -> Unit = { },
    ): Outcome<Socket, NotOpened> =
        object : DialOpen<Socket>(releases) {
            override suspend fun open(): Outcome<Socket, NotOpened> {
                val socket = Socket()
                opened += socket
                connects(opened.size)
                return Outcome.ok(socket)
            }

            override suspend fun release(value: Socket) = close(value)
        }.through(Interceptors.of(interceptor), call)

    private val dialsTwice =
        Around { attempt ->
            attempt().let { }
            attempt()
        }

    /** An interceptor that does [around] with the attempt it is given. */
    private class Around(
        private val around: suspend (attempt: suspend () -> CallResult<Any?>) -> CallResult<Any?>,
    ) : Interceptor {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = around { attempt.run() as CallResult<Any?> } as CallResult<R>
    }

    @Test
    fun theSocketAnInterceptorAnswersIsTheCallers() =
        runTest {
            val socket = dialled(Around { attempt -> attempt() }).fold({ it }, { throw AssertionError("$it") })
            assertSame(opened.single(), socket)
            assertEquals(0, socket.closes)
        }

    @Test
    fun aCallerCancelledInAnInterceptorAfterTheDialLeavesNothingOpen() =
        runTest {
            val dialing =
                async {
                    dialled(
                        Around { attempt ->
                            attempt().let { }
                            awaitCancellation()
                        },
                    )
                }
            runCurrent()
            assertEquals(0, opened.single().closes)
            dialing.cancel()
            runCurrent()
            assertEquals(1, opened.single().closes)
        }

    @Test
    fun aSocketAnInterceptorDoesNotAnswerIsClosed() =
        runTest {
            val refused =
                dialled(
                    Around { attempt ->
                        attempt().let { }
                        CallResult.failed(End.PeerFinished)
                    },
                )
            runCurrent()
            refused.fold({ throw AssertionError("answered") }, { assertSame<Any>(End.PeerFinished, assertIs<Intercepted>(it).why) })
            assertEquals(1, opened.single().closes)
        }

    @Test
    fun ofTwoSocketsAnInterceptorDialledTheOneItAnswersStaysOpen() =
        runTest {
            val second =
                dialled(dialsTwice).fold({ it }, { throw AssertionError("$it") })
            runCurrent()
            assertEquals(listOf(1, 0), opened.map { it.closes })
            assertSame(opened[1], second)
        }

    @Test
    fun theAnswerDoesNotWaitForTheCloseOfTheOtherSocket() =
        runTest {
            val second =
                dialled(dialsTwice, close = {
                    delay(30.seconds).also { _ ->
                        it.closes++
                    }
                }).fold({ it }, { throw AssertionError("$it") })
            assertEquals(0, currentTime)
            assertSame(opened[1], second)
            advanceUntilIdle()
            assertEquals(listOf(1, 0), opened.map { it.closes })
        }

    /** The config is the default one but for its dispatcher and an observer: no `CoroutineExceptionHandler` is added, so an uncaught throw fails the test. */
    private fun TestScope.defaultReleases(told: ArrayList<Observed>): Releases =
        TransportConfig.Default
            .withEndWork(StandardTestDispatcher(testScheduler))
            .observe(Scopes.Info, Observer { told += it })
            .releases

    @Test
    fun aCloseThatThrowsTakesNeitherTheAnswerNorTheOtherClosesWithIt() =
        runTest {
            val told = ArrayList<Observed>()
            val dialsFourTimes =
                Around { attempt ->
                    repeat(3) { attempt().let { } }
                    attempt()
                }
            val last =
                dialled(dialsFourTimes, defaultReleases(told), close = {
                    it.closes++
                    throw IllegalStateException("close failed")
                }).fold({ it }, { throw AssertionError("$it") })
            assertSame(opened[3], last)
            advanceUntilIdle()
            assertEquals(listOf(1, 1, 1, 0), opened.map { it.closes })
            // Each failure is a fact of the owner; none reached an uncaught handler (a runTest fails on one).
            assertEquals(3, told.count { it is ScopeReleaseThrew })
        }

    @Test
    fun anEndWaitsForTheClosesWithinItsBoundAndCutsWhatIsLeft() =
        runTest {
            val releases = Releases(StandardTestDispatcher(testScheduler), Watch.Off)
            dialled(dialsTwice, releases, close = {
                delay(1000.seconds)
                it.closes++
            }).fold({ it }, { throw AssertionError("$it") })
            runCurrent()
            assertEquals(1, releases.running)
            val before = currentTime
            releases.end(Shutdown.Graceful(5.seconds))
            assertEquals(5_000L, currentTime - before)
            runCurrent()
            assertEquals(0, releases.running)
            assertEquals(listOf(0, 0), opened.map { it.closes })
        }

    @Test
    fun anEndDoesNotWaitLongerThanTheClosesTake() =
        runTest {
            val releases = Releases(StandardTestDispatcher(testScheduler), Watch.Off)
            dialled(dialsTwice, releases, close = {
                delay(2.seconds)
                it.closes++
            }).fold({ it }, { throw AssertionError("$it") })
            runCurrent()
            val before = currentTime
            releases.end(Shutdown.Graceful(5.seconds))
            assertEquals(2_000L, currentTime - before)
            assertEquals(listOf(1, 0), opened.map { it.closes })
        }

    @Test
    fun anImmediateEndCutsTheClosesAtOnce() =
        runTest {
            val releases = Releases(StandardTestDispatcher(testScheduler), Watch.Off)
            dialled(dialsTwice, releases, close = {
                delay(2.seconds)
                it.closes++
            }).fold({ it }, { throw AssertionError("$it") })
            runCurrent()
            val before = currentTime
            releases.end(Shutdown.Immediate)
            assertEquals(0L, currentTime - before)
            assertEquals(listOf(0, 0), opened.map { it.closes })
        }

    @Test
    fun aSocketThatConnectsAfterTheAnswerIsClosed() =
        runTest {
            val faster =
                Around { attempt ->
                    backgroundScope.launch { attempt().let { } }.let { }
                    delay(1.seconds)
                    attempt()
                }
            val answered =
                dialled(faster, connects = { number ->
                    if (number ==
                        1
                    ) {
                        delay(5.seconds)
                    }
                }).fold({ it }, { throw AssertionError("$it") })
            assertSame(opened[1], answered)
            assertEquals(listOf(0, 0), opened.map { it.closes })
            advanceTimeBy(5.seconds)
            assertEquals(listOf(1, 0), opened.map { it.closes })
        }
}
