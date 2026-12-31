@file:OptIn(ExperimentalCoroutinesApi::class, InternalSocketApi::class)

package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** A server whose collector is cancelled after a connection was handed to it and before it ran again: no connection stays up. */
class FakeNetworkUndeliveredTests {
    @Test
    fun aConnectionHandedToACancelledCollectorEnds() =
        runTest {
            val net = FakeNetwork(this)
            val step = ByHand()
            val server = net.allocateServer(TcpConfig.Default)
            val collecting = Job()
            net.host("server") {
                launch(collecting + step) { server.bind(BindTo.anyAddress(Port(80))).collect { awaitCancellation() } }
            }
            runCurrent()
            step.run()
            backgroundScope.launch {
                net.connectTcp(Dial("server", 80), ClientTls.Plaintext) { awaitCancellation() }.fold({ }, { error("not connected: $it") })
            }
            runCurrent()
            assertEquals(1, net.liveLinks)
            collecting.cancel()
            step.run()
            runCurrent()
            assertEquals(0, net.liveLinks)
        }

    /** Runs what was given to it when the test says so. */
    private class ByHand : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = waiting.addLast(block)

        fun run() {
            while (true) (waiting.removeFirstOrNull() ?: return).run()
        }
    }
}
