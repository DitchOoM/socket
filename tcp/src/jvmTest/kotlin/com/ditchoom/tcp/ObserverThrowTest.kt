@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.Connected
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * An observer's throw is not caught (owner decision, §6): it reaches the delivery thread's uncaught route, with the
 * observer's own frame on its stack, and the connect it watched is not touched.
 */
class ObserverThrowTest {
    private class ObserverBug : IllegalStateException("observer bug")

    @Test
    fun anObserverThrowReachesTheUncaughtHandlerWithItsOwnStack() {
        val caught = CompletableFuture<Pair<Thread, Throwable>>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> caught.complete(t to e) }
        try {
            val bug = ObserverBug()
            val throwing = Observer { if (it is Connected) throw bug }
            runBlocking {
                val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
                try {
                    val config = TransportConfig.Default.leaked().observe(AllLayers.Info, throwing)
                    val answer =
                        connectTcp(
                            Dial("127.0.0.1", server.port),
                            ClientTls.Plaintext,
                            config = config,
                        ) { 42 }.orReturn { fail("not connected: $it") }
                    assertEquals(42, answer, "the connect is not touched by its observer's throw")
                } finally {
                    server.stopAccepting()
                }
            }
            val (thread, thrown) = caught.get(10, TimeUnit.SECONDS)
            assertSame(bug, thrown)
            assertTrue(
                thrown.stackTrace.any { it.className.startsWith(ObserverThrowTest::class.java.name) },
                "the observer's own frame is on the stack: ${thrown.stackTraceToString()}",
            )
            assertTrue(thread !== Thread.currentThread(), "delivered off the caller's thread")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}
