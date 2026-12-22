@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.http.Origin
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
