@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.http.Origin
import com.ditchoom.io.testkit.OpenCase
import com.ditchoom.io.testkit.cancelledAtEveryStep
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A caller that leaves while its connection is dialled leaves no connection behind on its owner. */
class ConnectCancelledTest {
    @Test
    fun aConnectionWhoseCallerLeftDuringTheDialIsEnded() =
        runTest {
            val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20)
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
            val connecting =
                async { owner.connectHttp2(net, Origin.Http("a.test"), Http2Options.Default.withDispatcher(Dispatchers.Unconfined)) }
            runCurrent()
            connecting.cancel()
            runCurrent()
            assertEquals(0, net.waiting, "a dial goes on for nobody")
            owner.shutdown(Shutdown.Immediate).let { }
        }

    /** Every step of the connect and of its connection's pump, the one that answers the caller among them. */
    @Test
    fun aConnectionWhoseCallerLeftAtAnyStepOfTheConnectIsEnded() =
        runTest {
            val steps =
                cancelledAtEveryStep { on ->
                    val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20)
                    val links = ArrayList<MachineHarness>()
                    val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
                    backgroundScope
                        .launch(on) {
                            delay(3.milliseconds)
                            if (net.waiting > 0) links += net.open()
                        }.let { }
                    object : OpenCase<Outcome<Http2Connection, Failure>> {
                        override suspend fun open() =
                            owner.connectHttp2(net, Origin.Http("a.test"), Http2Options.Default.withDispatcher(on))

                        override suspend fun close(opened: Outcome<Http2Connection, Failure>) =
                            opened.fold({ it.close(Shutdown.Immediate).let { } }, { })

                        override fun leftOpen() = List(net.waiting) { "a dial" } + links.filter { !it.isEnded }.map { "a connection" }

                        // A machine's link ends once, by its own flag, so this world has no way to count a second end.
                        override fun endedTwice() = emptyList<String>()
                    }
                }
            assertTrue(steps > 2, "$steps steps")
        }
}
