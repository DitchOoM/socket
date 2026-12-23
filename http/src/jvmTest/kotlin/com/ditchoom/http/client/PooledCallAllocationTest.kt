package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Method
import com.ditchoom.io.readEach
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.Lending
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.Dispatchers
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
            BuiltRequest(ex).readLent {
                body
                    .readEach {
                        sink += remaining
                        skip()
                    }.let { }
            }
        }
        call.startCoroutine(completion)
        val link = net.open()
        link.lending = Lending.Unchecked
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
        val rounds =
            AllocationWindows
                .roundsOn(longArrayOf(Thread.currentThread().id), ROUNDS) { repeat(PER_ROUND) { one() } }
                .all(0)
                .map { it / PER_ROUND }
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        val best = rounds.min()
        println(
            "ALLOC per pooled call (${if (c1) "C1" else "C2"}, min of $ROUNDS rounds of $PER_ROUND): $best B (rounds ${rounds.toList()})",
        )
        assertEquals(2L * ended, sink, "every response reached the handler")
        val pinned = if (c1) PINNED_C1 else PINNED
        assertTrue(best <= pinned, "a pooled call allocates $best B, was pinned at $pinned B")
    }

    private companion object {
        const val WARM_UP = 20
        const val ROUNDS = 8
        const val PER_ROUND = 2_000
        const val PINNED = 376L

        /**
         * With C2 off, 48 B more than the pieces handed to a collector cost here before. Its largest part is a slice of the content (88 B:
         * `HeapJvmBuffer` 40, `HeapByteBuffer` 48): head and content come in one chunk, of which the link keeps a share. A caller on a
         * dispatcher, which reads after the connection's turn, gets the slice too (measured with C1: the same objects, and 48 B for its
         * dispatched continuation). The rest is the response the block is lent (`LentResponse`, 32 B) and the `Success` (24 B), less what the
         * collector's loop needed.
         */
        const val PINNED_C1 = 424L
    }
}
