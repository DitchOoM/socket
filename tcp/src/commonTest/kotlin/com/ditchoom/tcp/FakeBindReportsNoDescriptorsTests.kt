@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FakeBindReportsNoDescriptorsTests {
    /**
     * A budget's first report hops to a real dispatcher, which runTest's virtual time never drives: a bind that reported
     * there would still be waiting after every task of the test's scheduler ran, and on JS and Native nothing else would
     * run it. A server of a fake network has no descriptor to report, so it is bound when the scheduler is idle.
     */
    @Test
    fun aBindOnAFakeNetworkIsDoneWhenTheSchedulerIsIdle() =
        runTest {
            val net = FakeNetwork(this)
            val config = TcpConfig.server(TransportConfig.Default.leaked())
            var bound: Outcome<TcpListener, Failure>? = null
            backgroundScope.launch { bound = bindOn(DescriptorBudget(), BindTo.anyAddress(Port(7000)), config, Reach.Through(net)) }
            runCurrent()
            val answer = assertNotNull(bound, "the bind is still waiting on a real dispatcher after the scheduler ran every task")
            assertTrue(answer.fold({ true }, { false }), "bound: $answer")
        }
}
