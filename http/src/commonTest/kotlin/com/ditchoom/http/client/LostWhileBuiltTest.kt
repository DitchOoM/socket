@file:OptIn(ExperimentalCoroutinesApi::class, HttpBindingApi::class, ExperimentalHttpApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.ReplaySafety
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** A request that fails, or whose caller is cancelled or gone, while it is built: what its call held is given back. */
class LostWhileBuiltTest {
    private val url = "$PLAIN/x"
    private val small = "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok"
    private val route = Route(Method.Post, ReplaySafety.Unsafe)

    private class Unencodable : RuntimeException()

    /** Buffers still held after [calls] on a client that then ended. */
    private suspend fun TestScope.heldAfter(calls: suspend TestScope.(ClientRig) -> Unit): Int {
        val counted = CountedMemory()
        val rig = ClientRig(memory = counted)
        // The client's memory is used, so that there is something to hold.
        val first = async { rig.http.get(url, Bodies.Text) }
        runCurrent()
        rig.link(PLAIN).feed(small)
        runCurrent()
        first.await().let { }
        calls(rig)
        rig.cut().let { }
        runCurrent()
        return counted.held
    }

    private class AMainThread(
        private val on: CoroutineDispatcher,
    ) : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher get() = this

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = on.dispatch(context, block)
    }

    private val throwing =
        object : BodyEncoder<String> by Bodies.PlainText {
            override fun encode(
                value: String,
                buffers: BufferFactory,
            ): ReadBuffer = throw Unencodable()
        }

    @Test
    fun aGeneratedCallWhoseHeaderIsRefused() =
        runTest {
            val held =
                heldAfter { rig ->
                    assertFails {
                        rig.http
                            .at(PLAIN)
                            .call(route) {
                                path("/x")
                                header(FieldName("x-user"), "a\r\nb")
                            }.readResult(Bodies.Text)
                            .let { }
                    }
                }
            assertEquals(0, held, "buffers nobody gave back")
        }

    @Test
    fun aGeneratedCallWhoseContentCannotBeEncoded() =
        runTest {
            val held =
                heldAfter { rig ->
                    assertFailsWith<Unencodable> {
                        rig.http
                            .at(PLAIN)
                            .call(route) {
                                path("/x")
                                body(throwing, "one")
                            }.readResult(Bodies.Text)
                            .let { }
                    }
                }
            assertEquals(0, held, "buffers nobody gave back")
        }

    @Test
    fun aGeneratedCallFromAMainThreadCancelledAsItsContentWasEncoded() =
        runTest {
            val held =
                heldAfter { rig ->
                    lateinit var job: Job
                    val encoder =
                        object : BodyEncoder<String> by Bodies.PlainText {
                            override fun encode(
                                value: String,
                                buffers: BufferFactory,
                            ): ReadBuffer = Bodies.PlainText.encode(value, buffers).also { job.cancel() }
                        }
                    job =
                        launch(AMainThread(StandardTestDispatcher(testScheduler)), CoroutineStart.LAZY) {
                            rig.http
                                .at(PLAIN)
                                .call(route) {
                                    path("/x")
                                    body(encoder, "one")
                                }.readResult(Bodies.Text)
                                .let { }
                        }
                    job.join()
                }
            assertEquals(0, held, "buffers nobody gave back")
        }

    /** Content that is written while the call runs, whose content type is no field value. */
    @Test
    fun aVerbWhoseStreamedContentTypeIsRefused() =
        runTest {
            val held =
                heldAfter { rig ->
                    assertFails {
                        rig.http
                            .post(
                                url,
                                HttpContent.streamed("text/plain\r\nx: y", TransferTotal.Known(1.bytes)) { },
                                Bodies.Text,
                            ).let { }
                    }
                }
            assertEquals(0, held, "buffers nobody gave back")
        }

    /** An encoder that took a buffer from the client's memory and then threw. */
    @Test
    fun aVerbWhoseEncoderTookABufferAndThrew() =
        runTest {
            val encoder =
                object : BodyEncoder<String> by Bodies.PlainText {
                    override fun encode(
                        value: String,
                        buffers: BufferFactory,
                    ): ReadBuffer {
                        buffers.allocate(16.bytes)
                        throw Unencodable()
                    }
                }
            val held =
                heldAfter { rig -> assertFailsWith<Unencodable> { rig.http.post(url, HttpContent.of(encoder, "one"), Bodies.Text) } }
            assertEquals(0, held, "buffers nobody gave back")
        }

    @Test
    fun aStepThatThrows() =
        runTest {
            val held =
                heldAfter { rig ->
                    val http = rig.http.at(PLAIN).step { _, _ -> throw Unencodable() }
                    assertFailsWith<Unencodable> { http.call(route) { path("/x") }.readResult(Bodies.Text) }
                }
            assertEquals(0, held, "buffers nobody gave back")
        }

    @Test
    fun aStepThatThrowsUnderAnInterceptor() =
        runTest {
            val held =
                heldAfter { rig ->
                    val through =
                        object : Interceptor {
                            override suspend fun <R> intercept(
                                call: CallInfo,
                                attempt: Attempt<R>,
                            ): CallResult<R> = attempt.run()
                        }
                    val http =
                        rig.http
                            .at(PLAIN)
                            .step { _, _ -> throw Unencodable() }
                            .intercept(through)
                    assertFailsWith<Unencodable> { http.call(route) { path("/x") }.readResult(Bodies.Text) }
                }
            assertEquals(0, held, "buffers nobody gave back")
        }

    @Test
    fun aMethodThatReturnsWhileItBuilds() = runTest { assertEquals(0, heldAfter { rig -> returnsEarly(rig) }, "buffers nobody gave back") }

    private fun returnsEarly(rig: ClientRig) {
        rig.http
            .at(PLAIN)
            .call(route) {
                path("/x")
                return
            }.let { }
    }

    /** The answer was read and the exchange went back with it: the next call has it, and what the first caller throws then takes nothing from it. */
    @Test
    fun aCallerThatThrowsAfterItsAnswer() =
        runTest {
            val held =
                heldAfter { rig ->
                    val http = rig.http.at(PLAIN)
                    val seen = ArrayList<String>()
                    val first =
                        async {
                            assertFailsWith<Unencodable> {
                                http.call(route) { path("/x") }.readLent {
                                    seen += "head"
                                    throw Unencodable()
                                }
                            }
                        }
                    runCurrent()
                    rig.net(PLAIN).link.feed(small)
                    runCurrent()
                    first.await().let { }
                    val next = async { http.call(route) { path("/y") }.readResult(Bodies.Text) }
                    runCurrent()
                    rig.net(PLAIN).link.feed(small)
                    runCurrent()
                    assertEquals("ok", assertIs<HttpResult.Success<String>>(next.await()).value)
                    assertEquals(listOf("head"), seen)
                }
            assertEquals(0, held, "buffers nobody gave back")
        }
}
