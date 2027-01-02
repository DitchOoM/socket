@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.OpenCase
import com.ditchoom.io.testkit.cancelledAtEveryStep
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Every TCP connect, cancelled at every step it takes: the socket is its caller's, who closes it, or was closed by the connect. */
class OpensLeaveNothingTests {
    /** Goes on after the dial it wraps connected: waits, dials again, and waits again. */
    private object DialsAgain : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            attempt.run().let { }
            delay(GAP)
            return attempt.run().also { delay(GAP) }
        }
    }

    private suspend fun TestScope.steps(
        config: TransportConfig,
        dial: suspend FakeNetwork.(Dial, TransportConfig) -> Outcome<TcpConnection, Failure>,
    ): Int =
        cancelledAtEveryStep { on ->
            val net = FakeNetwork(this, dispatcher = on)
            net.host("server") { launch { net.bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext) { serve { readEach { } } } } }
            net.path(oneWay = GAP)
            object : OpenCase<Outcome<TcpConnection, Failure>> {
                override suspend fun open() = net.dial(Dial("server", 80), config.withEndWork(on))

                override suspend fun close(opened: Outcome<TcpConnection, Failure>) = opened.fold({ it.abort() }, { })

                override fun leftOpen() = List(net.liveLinks) { "a socket" }

                override fun endedTwice() = List(net.closedTwice) { "a socket" }
            }
        }

    private val observed = TransportConfig.Default.observe(Tcp.Info, Observer { })
    private val intercepted = TransportConfig.Default.withInterceptor(DialsAgain)

    @Test
    fun aSocket() =
        runTest {
            val steps = steps(TransportConfig.Default) { to, config -> connect(to, ClientTls.Plaintext, config = config) }
            assertTrue(steps > 1, "$steps steps")
        }

    @Test
    fun aSocketOfAnObservedDial() =
        runTest {
            val steps = steps(observed) { to, config -> connect(to, ClientTls.Plaintext, config = config) }
            assertTrue(steps > 1, "$steps steps")
        }

    @Test
    fun aSocketThroughAnInterceptorThatDialsAgain() =
        runTest {
            val steps = steps(intercepted) { to, config -> connect(to, ClientTls.Plaintext, config = config) }
            assertTrue(steps > 4, "$steps steps")
        }

    @Test
    fun aSocketOnAnOwner() =
        runTest {
            val steps =
                steps(observed.withInterceptor(DialsAgain)) { to, config ->
                    connectTcp(ConnectionScope(CoroutineScope(SupervisorJob())), to, ClientTls.Plaintext, config = config)
                }
            assertTrue(steps > 4, "$steps steps")
        }

    private companion object {
        val GAP = 3.milliseconds
    }
}
