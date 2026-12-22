package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Method
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one whole call through the pooled client allocates once warm, on one thread, with recording off (the default): begin,
 * place on the connection, send, the response's head and content, the handler, the connection given back. The figure is
 * pinned: a connection that can be recorded costs a recording-off call nothing more than one that cannot. Each round is
 * measured alone and the smallest is gated; `jvmAllocationC1Test` runs it again with -XX:TieredStopAtLevel=1.
 */
class PooledCallAllocationTest {
    private var sink = 0L
    private var ended = 0
    private val completion =
        object : Continuation<Any?> {
            override val context: CoroutineContext get() = EmptyCoroutineContext

            override fun resumeWith(result: Result<Any?>) {
                result.getOrThrow()
                ended++
            }
        }
    private val handler =
        FlowCollector<ReadBuffer> { chunk ->
            sink += chunk.remaining()
            chunk.position(chunk.limit())
        }
    private val response = "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nhi".toReadBuffer()
    private val net = VirtualTransport(VirtualClock())
    private val http =
        httpForTest(
            net,
            com.ditchoom.http.Origin
                .Http("example.test"),
            BufferFactory.managed(),
            HttpSettings.Default.withDispatcher(Dispatchers.Unconfined),
        )

    @AfterTest
    fun close() = runBlocking { http.endNow() }

    @Test
    fun aPooledCallWithRecordingOffAllocatesWhatItDid() {
        val route = Route(Method.Get, ReplaySafety.Safe)
        val call: suspend () -> Any? = {
            val ex = http.begin(route)
            ex.path("/a")
            ex.readEach(handler)
        }
        call.startCoroutine(completion)
        val link = net.open()
        link.discardOutput()

        fun one() {
            call.startCoroutine(completion)
            response.position(0)
            link.feed(response)
            link.discardOutput()
        }
        link.feed(response)
        link.discardOutput()
        repeat(WARM_UP * PER_ROUND) { one() }
        val rounds = LongArray(ROUNDS) { AllocationWindows.bytesOf { repeat(PER_ROUND) { one() } } / PER_ROUND }
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        val best = rounds.min()
        println(
            "ALLOC per pooled call (${if (c1) "C1" else "C2"}, min of $ROUNDS rounds of $PER_ROUND): $best B (rounds ${rounds.toList()})",
        )
        assertEquals(2L * ended, sink, "every response reached the handler")
        assertTrue(best <= PINNED, "a pooled call allocates $best B, was pinned at $PINNED B")
    }

    private companion object {
        const val WARM_UP = 20
        const val ROUNDS = 8
        const val PER_ROUND = 2_000
        const val PINNED = 376L
    }
}
