@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * An owner that ends its connections on a real thread (the default config's ending work) wakes a connection's machine on the virtual
 * link from that thread, while the test drives it from its own. The link refuses that with a clear message; before it did, the
 * machine ran twice at once and the test saw a sans-io contract violation (cut after cut of Mark.Finished) far from its cause.
 */
class Http2OwnerThreadTest {
    /** A dispatcher on a real thread that says when everything dispatched to it has run. */
    private class RealThreadUntilQuiet : CoroutineDispatcher() {
        private val running = AtomicInt(0)
        val quiet = CompletableDeferred<Unit>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            running.incrementAndFetch().let { }
            Dispatchers.Default.dispatch(
                context,
                Runnable {
                    block.run()
                    if (running.decrementAndFetch() == 0) quiet.complete(Unit)
                },
            )
        }
    }

    @Test
    fun anOwnerEndingOnAnotherThreadIsRefusedByTheLinkNotShownAsAContractViolation() =
        runTest {
            val realThread = RealThreadUntilQuiet()
            val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 64 * 1024, BufferFactory.managed())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(realThread))
            val options = Http2Options.Default.withDispatcher(Dispatchers.Unconfined)
            val connecting = async { owner.connectHttp2(net, Origin.Https("example.test"), options) }
            runCurrent()
            val peer = Http2Peer(net.open())
            peer.hello()
            connecting.await()
            val ending = async { owner.shutdown() }
            runCurrent()
            // The owner's ending work woke the connection from its own thread and has nothing left to run: the order is forced, not timed.
            withContext(Dispatchers.Default) { realThread.quiet.await() }
            val refused = assertFailsWith<IllegalStateException> { peer.finish() }
            assertTrue("second thread" in refused.message.orEmpty(), refused.message)
            ending.cancel()
        }
}
