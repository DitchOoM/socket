package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What [com.ditchoom.quic.QuicListener.serve] documents: its handlers are not tied to one thread or loop. Two connections' handlers
 * are held inside their blocks at once by a latch that opens only when both have arrived, so they cannot share a thread; each is
 * recorded where it ran, and both then complete.
 */
class ServerHandlersOnTwoThreadsTests {
    @Test
    fun twoConnectionsHandlersRunOnDifferentThreadsAtOnceAndBothComplete() =
        recordedBlocking {
            val bothInside = CountDownLatch(2)
            val ran = List(2) { CompletableDeferred<Thread>() }
            val arrivals = AtomicInteger()
            coroutineScope {
                connectionScope {
                    val options = coreTestOptions.withCertificateCheck(QuicCertificateCheck.Skipped)
                    val listener =
                        bindQuic(
                            Quiche,
                            BindTo.Ephemeral,
                            ALPN,
                            platformTlsConfig(),
                            options.forServer(),
                        ).orReturn { fail("not bound: $it") }
                    val serving =
                        launch {
                            listener.serve {
                                val mine = arrivals.getAndIncrement()
                                val thread = Thread.currentThread()
                                bothInside.countDown()
                                // Blocks this thread until the other handler is inside too: one thread cannot be in both.
                                check(bothInside.await(30, TimeUnit.SECONDS)) { "the other handler never came inside" }
                                ran[mine].complete(thread)
                            }
                        }
                    try {
                        List(2) {
                            async {
                                connectionScope {
                                    val connection =
                                        connectQuic(Quiche, Dial("127.0.0.1", listener.port), ALPN, options)
                                            .orReturn { fail("no connection: $it") }
                                    // It stays until both handlers ran: one that ends with nothing to read before it is accepted is handed to none.
                                    withTimeout(30.seconds) { ran.awaitAll() }
                                    connection.close()
                                }
                            }
                        }.awaitAll()
                        val threads = ran.map { it.await() }
                        assertEquals(2, arrivals.get(), "handlers run")
                        assertNotEquals(threads[0], threads[1], "two connections' handlers ran on one thread")
                    } finally {
                        listener.closeAll()
                        serving.join()
                    }
                }
            }
        }

    private companion object {
        val ALPN = Alpn("test")
    }
}
