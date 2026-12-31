@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.writeText
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What an HTTP/1.1 connection takes in for a block that does not read: up to its bound, and then the server waits. */
class HeldBytesTest {
    private val size = 6.MiB

    /** How much of the content had arrived when the block, which read nothing, held the connection; then the block reads the rest. */
    private suspend fun TestScope.arrivedFor(
        url: String,
        port: Int,
        // A read limit keeps a timer on the test's clock, which is what lets advanceUntilIdle run the fake network's work to its end.
        owners: TransportConfig = TransportConfig.Default.withReadPolicy(Deadline.Within(15.seconds)),
        settings: HttpSettings = HttpSettings.Default,
        then: (ByteCount) -> Unit,
    ) {
        val net = FakeNetwork(this)
        net.host("files.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(port)), ServerTls.Plaintext, config = net.config()) {
                        serve {
                            var isFirst = true
                            readEach {
                                skip()
                                if (!isFirst) return@readEach
                                isFirst = false
                                this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: ${size.inWholeBytes}\r\n\r\n") }.let { }
                                // As big as one read.
                                val block = "x".repeat(64 * 1024)
                                repeat((size.inWholeBytes / block.length).toInt()) { this@serve.write { writeText(block) }.let { } }
                            }.let { }
                        }
                    }.let { }
            }
        }
        val http = net.httpClient(ConnectionScope(backgroundScope, net.config(owners)), settings)
        val gate = CompletableDeferred<Unit>()
        val began = CompletableDeferred<HttpResponse>()
        var read = 0L
        val call =
            async {
                http.get(url) {
                    began.complete(this)
                    gate.await()
                    body.readEach {
                        read += remaining
                        skip()
                    }
                }
            }
        // The block's own start, or the call's answer when it never came to one.
        val ended = launch { call.await().let { began.completeExceptionally(AssertionError("the block never ran: $it")) } }
        val held = began.await()
        // The network's path has no delay, so all that arrives for a block that does not read has arrived when nothing is due now.
        runCurrent()
        then(held.download.received)
        gate.complete(Unit)
        ended.join()
        assertEquals(size.inWholeBytes, read)
    }

    private fun assertBound(
        bound: ByteCount,
        arrived: ByteCount,
    ) {
        assertTrue(arrived <= bound, "$arrived arrived with a bound of $bound")
        assertTrue(arrived.inWholeBytes > bound.inWholeBytes / 2, "the bound is used, not a smaller one: $arrived of $bound")
    }

    @Test
    fun aBlockThatDoesNotReadHoldsTheServerBackAtOneMebibyte() =
        runTest { arrivedFor("http://files.test/big", 80) { assertBound(1.MiB, it) } }

    /** The version is known only once the server's TLS handshake is over: the bound holds on that connection too. */
    @Test
    fun theBoundHoldsWhereTheServerPickedHttp11InItsHandshake() =
        runTest { arrivedFor("https://files.test/big", 443) { assertBound(1.MiB, it) } }

    @Test
    fun theSmallerOfTheClientsBoundAndItsOwnersHolds() =
        runTest {
            val small = TransportConfig.Default.withHeldBytes(256.KiB)
            arrivedFor("http://files.test/big", 80, owners = small) { assertBound(256.KiB, it) }
        }

    @Test
    fun theAppsOwnBoundHolds() =
        runTest {
            val wide = HttpSettings.Default.withHeldBytes(4.MiB)
            arrivedFor("https://files.test/big", 443, settings = wide) { assertBound(4.MiB, it) }
        }
}
