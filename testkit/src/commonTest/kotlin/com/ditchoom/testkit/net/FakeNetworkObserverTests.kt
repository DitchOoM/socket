@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.Tcp
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * What a connection made on the fake network tells its observer is delivered by the network's own dispatcher, so a test that runs
 * its scheduler has every fact: it never waits for a real thread, which virtual time does not wait for either.
 */
class FakeNetworkObserverTests {
    @Test
    fun aFactIsDeliveredWhenTheTestsSchedulerRunsNotWhenARealThreadGetsToIt() =
        runTest {
            val net = FakeNetwork(this)
            val seen = ArrayList<Observed>()
            val config =
                TransportConfig.Default.observe(
                    Tcp.Info,
                    Observer {
                        // An observer that takes its time: on a real thread its deliveries trail the test; on the network's dispatcher they cannot.
                        if (it is Ended) {
                            val busy = TimeSource.Monotonic.markNow()
                            while (busy.elapsedNow() < SLOW) Unit
                        }
                        seen += it
                    },
                )
            val bound = CompletableDeferred<Unit>()
            net.host("chat.test") {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(7000)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            bound.await()
            repeat(CONNECTIONS) { net.connectTcp(Dial("chat.test", 7000), ClientTls.Plaintext, config = config) { } }
            runCurrent()
            // Counted in one go with nothing awaited: a real thread would still be delivering some of them.
            assertEquals(CONNECTIONS, seen.count { it is Ended }, "every end was told before the scheduler ran out of work")
        }

    @Test
    fun noFactIsDeliveredUntilTheTestsSchedulerRunsSoNothingElseCanLetAnObserverGo() =
        runTest {
            val net = FakeNetwork(this)
            val seen = ArrayList<Observed>()
            val config = net.config().observe(Tcp.Info, Observer { seen += it })
            val bound = CompletableDeferred<Unit>()
            net.host("chat.test") {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(7001)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            runCurrent()
            bound.await()
            net.connectTcp(Dial("chat.test", 7001), ClientTls.Plaintext, config = config) { }
            // Delivery rides the test's dispatcher: the observer is only ever called inside a step of the scheduler the test runs, on its
            // thread, so an observer that waited for the test to do something later could never be let go (the spin this pins).
            runCurrent()
            assertEquals(true, seen.any { it is Ended }, "told inside the scheduler's own steps")
        }

    private companion object {
        const val CONNECTIONS = 10
        val SLOW = 30.milliseconds
    }
}
