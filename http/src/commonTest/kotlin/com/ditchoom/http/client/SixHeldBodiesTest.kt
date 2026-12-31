@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.writeText
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Every place of an HTTP/1.1 pool taken by an answer its app does not read yet, each larger than what a connection holds for it. */
class SixHeldBodiesTest {
    private val size = 256.KiB.inWholeBytes

    @Test
    fun sixAnswersHeldForMinutesAreReadToTheirEndAndTheSeventhCallWaitsForAPlace() =
        runTest {
            val net = FakeNetwork(this)
            net.host("files.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                            serve {
                                readEach {
                                    skip()
                                    this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: $size\r\n\r\n") }.let { }
                                    val block = "x".repeat(16 * 1024)
                                    repeat((size / block.length).toInt()) { this@serve.write { writeText(block) }.let { } }
                                }.let { }
                            }
                        }.let { }
                }
            }
            val http =
                net.httpClient(ConnectionScope(backgroundScope, net.config()), HttpSettings.Default.withHeldBytes(64.KiB))
            val back = CompletableDeferred<Unit>()

            fun call(wait: CompletableDeferred<Unit>) =
                async {
                    http.get("http://files.test/big") {
                        wait.await()
                        var read = 0L
                        body.readEach {
                            read += remaining
                            skip()
                        }
                        read
                    }
                }
            // Begun one after the other: each limit falls due at a time of its own, and each time all calls are looked at.
            val held =
                List(6) {
                    delay(100.milliseconds)
                    call(back)
                }
            delay(100.milliseconds)
            val seventh = call(CompletableDeferred(Unit))
            delay(5.minutes)
            assertFalse(held.any { it.isCompleted }, "nothing is cut while the app does not read")
            assertFalse(seventh.isCompleted, "the default wait for a place has no limit, and the silence limit is not one")
            back.complete(Unit)
            assertEquals(List(6) { size }, held.awaitAll().map { it.success() })
            assertEquals(size, seventh.await().success())
        }
}
