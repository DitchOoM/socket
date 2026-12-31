@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.Intercepted
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** `connectTcp` through an interceptor that goes on after the dial connected: only the socket it answers stays up. */
class FakeNetworkInterceptedDialTests {
    private fun TestScope.serving(): FakeNetwork {
        val net = FakeNetwork(this)
        net.host("server") { launch { net.bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext) { serve { awaitCancellation() } } } }
        return net
    }

    private val to = Dial("server", 80)

    /** What such a dial closes, it closes in the test's own steps. */
    private fun FakeNetwork.through(interceptor: Interceptor) = config().withInterceptor(interceptor)

    @Test
    fun aDialRepeatedAfterASuccessLeavesOneSocketUp() =
        runTest {
            val net = serving()
            val config = net.through(DialsTwice)
            net
                .connectTcp(to, ClientTls.Plaintext, config = config) {
                    runCurrent()
                    assertEquals(2, net.dials("server"))
                    assertEquals(1, net.liveLinks)
                }.fold({ }, { error("not connected: $it") })
        }

    @Test
    fun aDialAnsweredAsAFailureLeavesNoSocketUp() =
        runTest {
            val net = serving()
            val refused = net.connectTcp(to, ClientTls.Plaintext, config = net.through(Refuses)) { }
            runCurrent()
            refused.fold({ error("connected") }, { assertSame<Any>(End.PeerFinished, assertIs<Intercepted>(it).why) })
            assertEquals(1, net.dials("server"))
            assertEquals(0, net.liveLinks)
        }

    @Test
    fun aCallerCancelledInTheInterceptorLeavesNoSocketUp() =
        runTest {
            val net = serving()
            val dialing = launch { net.connectTcp(to, ClientTls.Plaintext, config = net.through(Waits)) { }.fold({ }, { }) }
            runCurrent()
            assertEquals(1, net.liveLinks)
            dialing.cancel()
            runCurrent()
            assertEquals(0, net.liveLinks)
        }

    private object DialsTwice : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            return attempt.run()
        }
    }

    private object Refuses : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            return CallResult.failed(End.PeerFinished)
        }
    }

    private object Waits : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            awaitCancellation()
        }
    }
}
