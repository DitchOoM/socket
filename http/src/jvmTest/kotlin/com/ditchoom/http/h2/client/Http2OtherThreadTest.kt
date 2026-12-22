@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The link refuses to be driven from a second thread. A JVM test: only a platform with threads has a second one (the JS and wasm targets
 * run everything on one, so the owner's ending work never runs "elsewhere" there).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2OtherThreadTest {
    /** A dispatcher on a real thread that says when everything dispatched to it has run: the owner's ending work, off the test's thread. */
    private class RealThreadUntilQuiet : CoroutineDispatcher() {
        private val running = AtomicInteger(0)
        val quiet = CompletableDeferred<Unit>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            running.incrementAndGet()
            Dispatchers.Default.dispatch(
                context,
                Runnable {
                    block.run()
                    if (running.decrementAndGet() == 0) quiet.complete(Unit)
                },
            )
        }
    }

    @Test
    fun anOwnerEndingOnAnotherThreadIsRefusedByTheLinkNotShownAsAContractViolation() =
        runTest {
            val realThread = RealThreadUntilQuiet()
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(realThread))
            val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 8 * 1024 * 1024, BufferFactory.managed())
            val options = Http2Options.Default.withDispatcher(Dispatchers.Unconfined)
            val connecting = async { owner.connectHttp2(net, Origin.Https("example.test"), options) }
            runCurrent()
            val peer = Http2Peer(net.open())
            peer.hello()
            connecting.await().fold({ it }, { fail("connect failed: $it") })
            val ending = async { owner.shutdown() }
            runCurrent()
            // The owner's ending work woke the connection from its own thread and has nothing left to run: the order is forced, not timed.
            withContext(Dispatchers.Default) { realThread.quiet.await() }
            val refused = assertFailsWith<IllegalStateException> { peer.finish() }
            assertTrue("second thread" in refused.message.orEmpty(), refused.message)
            ending.cancel()
        }
}
