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
import java.util.concurrent.ConcurrentLinkedQueue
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
    /** Keeps what is dispatched to it until the test runs it, on the thread the test chooses: the owner's ending work, off the test's thread. */
    private class HeldWork : CoroutineDispatcher() {
        private val held = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            held.add(block)
        }

        /** Runs what is held, and what that dispatches, on this thread; answers how many. */
        fun runAll(): Int = generateSequence { held.poll() }.onEach { it.run() }.count()
    }

    @Test
    fun anOwnerEndingOnAnotherThreadIsRefusedByTheLinkNotShownAsAContractViolation() =
        runTest {
            val ending = HeldWork()
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(ending))
            val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 8 * 1024 * 1024, BufferFactory.managed())
            val options = Http2Options.Default.withDispatcher(Dispatchers.Unconfined)
            val connecting = async { owner.connectHttp2(net, Origin.Https("example.test"), options) }
            runCurrent()
            val peer = Http2Peer(net.open())
            peer.hello()
            connecting.await().fold({ it }, { fail("connect failed: $it") })
            val shutdown = async { owner.shutdown() }
            runCurrent()
            // The shutdown's timer and its end both run here, whole, while the test's thread waits: no two threads run at once.
            assertTrue(withContext(Dispatchers.Default) { ending.runAll() } > 0, "the owner's end has work")
            val refused = assertFailsWith<IllegalStateException> { peer.finish() }
            assertTrue("second thread" in refused.message.orEmpty(), refused.message)
            shutdown.cancel()
        }
}
