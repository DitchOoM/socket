@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** Which callers of a blocking resolver share a lookup, and what one that ran out of time is told: every step runs when the test says. */
class SharedLookupTests {
    private val name = Host("slow.test") as Host.Name
    private val home = AskedOn.DefaultNetwork(setOf(IpAddress("192.0.2.7")))
    private val found = Resolution.Resolved(listOf(IpAddress("192.0.2.1")))

    /** Lookup threads that take a lookup only when the test gives them one. */
    private class ByHand : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queued += block
        }

        fun runAll() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    private val threads = ByHand()
    private val asked = ArrayList<Host.Name>()

    private fun resolver(networkNow: suspend () -> AskedOn = { home }) =
        BlockingHostResolver(threads, networkNow) {
            asked += it
            found
        }

    @Test
    fun callersOfOneNameShareItsLookupAndTheNextOneAfterItsAnswerGetsAnother() =
        runTest {
            val resolver = resolver()
            val callers = List(20) { async { resolver.resolve(name) } }
            runCurrent()
            threads.runAll()
            assertEquals(List(20) { found }, callers.map { it.await() })
            assertEquals(listOf(name), asked)
            val later = async { resolver.resolve(name) }
            runCurrent()
            threads.runAll()
            later.await()
            assertEquals(listOf(name, name), asked)
        }

    @Test
    fun aCallerThatJoinsWhileTheLookupIsInsideTheSystemHasItsAnswer() =
        runTest {
            val joined = ArrayList<Resolution>()
            lateinit var resolver: BlockingHostResolver
            resolver =
                BlockingHostResolver(threads, { home }) {
                    asked += it
                    launch { joined += resolver.resolve(name) }
                    testScheduler.runCurrent()
                    found
                }
            val first = async { resolver.resolve(name) }
            runCurrent()
            threads.runAll()
            assertEquals(found, first.await())
            runCurrent()
            assertEquals(listOf<Resolution>(found), joined)
            assertEquals(listOf(name), asked)
        }

    @Test
    fun aLookupStuckOnTheNetworkBeforeDoesNotAnswerForTheNextOne() =
        runTest {
            var network = home
            val resolver = resolver { network }
            val before = async { resolver.resolve(name) }
            runCurrent()
            network = AskedOn.DefaultNetwork(setOf(IpAddress("198.51.100.7")))
            val after = async { resolver.resolve(name) }
            runCurrent()
            threads.runAll()
            assertEquals(listOf(found, found), listOf(before.await(), after.await()))
            assertEquals(listOf(name, name), asked)
        }

    @Test
    fun aCallerAfterAMoveDoesNotWaitForTheLookupThatIsInsideTheSystem() =
        runTest {
            var network = home
            val refused = Resolution.Failed(name, ResolveFailure.Unexplained)
            val afterTheMove = ArrayList<Resolution>()
            lateinit var resolver: BlockingHostResolver
            resolver =
                BlockingHostResolver(threads, { network }) {
                    asked += it
                    if (asked.size > 1) return@BlockingHostResolver found
                    network = AskedOn.DefaultNetwork(setOf(IpAddress("198.51.100.7")))
                    launch { afterTheMove += resolver.resolve(name) }
                    testScheduler.runCurrent()
                    refused
                }
            val before = async { resolver.resolve(name) }
            runCurrent()
            threads.runAll()
            assertEquals<Resolution>(refused, before.await())
            runCurrent()
            assertEquals(listOf<Resolution>(found), afterTheMove)
        }

    @Test
    fun aQueuedLookupIsMadeAsLongAsOneCallerWaitsAndNotAfterTheLast() =
        runTest {
            val resolver = resolver()
            val leaves = async { resolver.resolve(name) }
            val stays = async { resolver.resolve(name) }
            runCurrent()
            leaves.cancel()
            runCurrent()
            threads.runAll()
            assertEquals(found, stays.await())
            val alone = async { resolver.resolve(name) }
            runCurrent()
            alone.cancel()
            runCurrent()
            // The lookup nobody waits for is still queued: a new caller does not join it.
            val next = async { resolver.resolve(name) }
            runCurrent()
            threads.runAll()
            assertEquals(found, next.await())
            assertEquals(listOf(name, name), asked)
        }

    @Test
    fun anExceptionOfTheLookupReachesEachCallerAndEndsNothingElse() =
        runTest {
            val resolver = BlockingHostResolver(threads, { home }) { throw IllegalStateException("no answer") }
            val callers = List(2) { async { runCatching { resolver.resolve(name) }.exceptionOrNull()?.message } }
            runCurrent()
            threads.runAll()
            assertEquals(listOf<String?>("no answer", "no answer"), callers.map { it.await() })
        }

    private suspend fun TransportConfig.lookupFailure(): TransportFailure =
        assertFailsWith<TransportException> { endpointsOf(Dial("slow.test", 443)) }.failure

    @Test
    fun aNameThatNeverGotAThreadWasNotAskedAndOneThatDidIsTimedOut() =
        runTest {
            val config = TransportConfig.Default.withConnectTimeout(5.seconds)
            val queued = resolver()
            assertEquals(
                TransportFailure.UnknownHost.ResolveFailed(name, ResolveFailure.NotAsked),
                config.withNameResolution(NameResolution.Via(queued)).lookupFailure(),
            )
            assertEquals(5_000, currentTime)
            threads.runAll()
            assertEquals(emptyList(), asked)

            val stuck =
                BlockingHostResolver(threads, { home }) {
                    asked += it
                    // Inside the system's call: the caller's time passes.
                    testScheduler.advanceTimeBy(6.seconds)
                    testScheduler.runCurrent()
                    found
                }
            val failure = async { config.withNameResolution(NameResolution.Via(stuck)).lookupFailure() }
            runCurrent()
            threads.runAll()
            assertEquals(TransportFailure.UnknownHost.ResolveFailed(name, ResolveFailure.TimedOut), failure.await())
        }
}
