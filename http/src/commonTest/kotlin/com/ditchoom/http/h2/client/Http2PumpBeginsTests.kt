package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame

/** An end of a connection that comes while its pump is being started: the pump is handed to its dispatcher, and whoever starts it has not been answered yet. */
class Http2PumpBeginsTests {
    /** Keeps what it is handed until [run], and runs [firstHandOff] as the first of it comes. */
    private class Held(
        private val firstHandOff: () -> Unit,
    ) : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()
        private var handed = 0

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
            if (handed++ == 0) firstHandOff()
        }

        fun run() {
            while (true) (waiting.removeFirstOrNull() ?: return).run()
        }
    }

    @Test
    fun anEndThatComesBeforeThePumpBeganWaitsForIt() =
        runTest {
            val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20, BufferFactory.managed())
            val apart = CoroutineScope(Dispatchers.Unconfined)
            lateinit var core: Http2Core
            val ends = ArrayList<Deferred<ShutdownReport>>()
            val pumps = Held { ends += apart.async { core.closeAlone(Shutdown.Immediate) } }
            core = Http2Core(net, Origin.Https("example.test"), Http2Options.Default.withDispatcher(pumps), OnThrow.Cut)
            core.start()
            assertFalse(ends.single().isCompleted, "the pump has not run yet: a connection that is over runs nothing any more")
            pumps.run()
            assertSame(ShutdownReport.Clean.Confirmed, ends.single().await())
        }
}
