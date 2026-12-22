@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** The fake network on the process's own clock, which is what a user's connection has: no deadline fires here, so no virtual time is needed. */
private class OnTheProcessClock(
    private val inner: VirtualTransport,
) : Transport by inner {
    override val clock: Clock = TransportConfig.Default.clocks.monotonic
}

/**
 * What a DATA chunk costs the HTTP/2 client connection's io, on the thread that carries it, once warm, over a scripted server.
 *
 * Reads: a DATA frame goes from the link's receive chunk to the caller's block as a piece of that memory, 0 B: no wrapper, no copy.
 * Writes: the caller's own buffer is lent to the lane, framed where it lies and let go of by the link; a write the lane took at once
 * allocates 0 B. One that waits for the peer's window allocates what any call that suspends does, `SUSPENDED_WRITE_MAX_BYTES`, and
 * nothing of the bytes'. `jvmAllocationC1Test` runs all of them with C2 off.
 */
class Http2AllocationTest {
    private val example = Origin.Https("example.test")

    private class Rig(
        val peer: Http2Peer,
        val exchange: Http2Exchange,
        val response: Http2Response,
    )

    private fun request(method: Method = Method.Post): RequestHead {
        val list = FieldList(BufferFactory.managed())
        list.add(FieldName("host"), "example.test")
        return RequestHead(method, RequestTarget("/up"), HttpVersion.Http2, list)
    }

    private suspend fun rig(window: Long): Rig {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val options = Http2Options.Default.withDispatcher(Dispatchers.Unconfined)
        val connecting = CoroutineScope(Dispatchers.Unconfined).launch { }
        connecting.join()
        val opened = kotlinx.coroutines.CompletableDeferred<Outcome<Http2Connection>>()
        CoroutineScope(Dispatchers.Unconfined).launch { opened.complete(owner.connectHttp2(OnTheProcessClock(net), example, options)) }
        val link = net.open()
        val peer = Http2Peer(link)
        peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to window)
        val connection = opened.await().fold({ it }, { fail("no connection: $it") })
        // The connection's own window: a gigabyte more than the protocol's first 65,535.
        peer.windowUpdate(0, 1 shl 30)
        val exchange = connection.open(request()).fold({ it }, { fail("no stream: $it") })
        peer.frames()
        peer.head(1, 200)
        val response = exchange.response().fold({ it }, { fail("no response: $it") })
        return Rig(peer, exchange, response)
    }

    @Test
    fun aDataChunkReadThroughTheResponseBodyCostsNothing() =
        runBlocking {
            val rig = rig(window = 1L shl 20)
            val frames = rig.peer.prebuilt(Http2Peer.DATA, stream = 1, bytes = CHUNK_BYTES, count = CHUNKS)
            val body = rig.response.body
            var chunks = 0
            // No local suspend function: its own continuation would be charged to every chunk.
            repeat(WARM_UP) {
                frames.position(0)
                rig.peer.feed(frames)
                repeat(CHUNKS) { body.read(atLeast = 1) { skip() }.fold({ chunks++ }, { fail("no bytes: $it") }) }
                rig.peer.discard()
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    frames.position(0)
                    rig.peer.feed(frames)
                    repeat(CHUNKS) { body.read(atLeast = 1) { skip() }.fold({ chunks++ }, { fail("no bytes: $it") }) }
                    rig.peer.discard()
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println("[h2 read] $best B over ${ROUNDS * CHUNKS} DATA chunks fed and read ($chunks read in all)")
            assertTrue(chunks >= (WARM_UP + ROUNDS) * CHUNKS)
            assertEquals(0L, best, "a DATA chunk fed and read allocates: a wrapper, a box or a copy per chunk")
            rig.exchange.reset(
                com.ditchoom.http.h2
                    .H2StreamCode(com.ditchoom.http.h2.H2Code.Cancel),
            )
        }

    @Test
    fun aDataChunkKeptInsteadOfReadCostsOnlyItsSliceAndHandle() =
        runBlocking {
            val rig = rig(window = 1L shl 20)
            val frames = rig.peer.prebuilt(Http2Peer.DATA, stream = 1, bytes = CHUNK_BYTES, count = CHUNKS)
            val body = rig.response.body
            var kept = 0
            // No local suspend function: its own continuation would be charged to every chunk.
            repeat(WARM_UP) {
                frames.position(0)
                rig.peer.feed(frames)
                repeat(CHUNKS) {
                    body.read(atLeast = 1) { retain() }.fold({
                        it.close()
                        kept++
                    }, { fail("no bytes: $it") })
                }
                rig.peer.discard()
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    frames.position(0)
                    rig.peer.feed(frames)
                    repeat(CHUNKS) {
                        body.read(atLeast = 1) { retain() }.fold({
                            it.close()
                            kept++
                        }, { fail("no bytes: $it") })
                    }
                    rig.peer.discard()
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println("[h2 kept] ${best.toDouble() / (ROUNDS * CHUNKS)} B a DATA chunk kept and closed ($kept kept in all)")
            assertTrue(
                best <= KEPT_CHUNK_MAX_BYTES * ROUNDS * CHUNKS,
                "a kept DATA chunk allocates ${best.toDouble() / (ROUNDS * CHUNKS)} B, over the pinned $KEPT_CHUNK_MAX_BYTES B",
            )
            rig.exchange.reset(
                com.ditchoom.http.h2
                    .H2StreamCode(com.ditchoom.http.h2.H2Code.Cancel),
            )
        }

    @Test
    fun aWriteTheLaneTakesAtOnceCostsNothing() =
        runBlocking {
            val rig = rig(window = Int.MAX_VALUE.toLong())
            val payload = BufferFactory.managed().allocate(CHUNK_BYTES.bytes)
            for (i in 0 until CHUNK_BYTES) payload.writeByte(i.toByte())
            val body = rig.exchange.body
            repeat(WARM_UP) {
                repeat(CHUNKS) {
                    payload.position(0)
                    payload.setLimit(CHUNK_BYTES)
                    body.write(payload).fold({ }, { fail("write failed: $it") })
                }
                rig.peer.discard()
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    repeat(CHUNKS) {
                        payload.position(0)
                        payload.setLimit(CHUNK_BYTES)
                        body.write(payload).fold({ }, { fail("write failed: $it") })
                    }
                    rig.peer.discard()
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println("[h2 write] $best B over ${ROUNDS * CHUNKS} writes the lane took at once")
            assertEquals(0L, best, "a write the lane took at once allocates: a continuation, a waiter or a wrapper")
            rig.exchange.reset(
                com.ditchoom.http.h2
                    .H2StreamCode(com.ditchoom.http.h2.H2Code.Cancel),
            )
        }

    @Test
    fun aWriteThatWaitsForTheWindowCostsOnlyWhatASuspendedCallCosts() =
        runBlocking {
            // The stream's window is 0: every write waits, and the peer's WINDOW_UPDATE (fed again and again, built once) lets one through.
            val rig = rig(window = 0L)
            val payload = BufferFactory.managed().allocate(CHUNK_BYTES.bytes)
            for (i in 0 until CHUNK_BYTES) payload.writeByte(i.toByte())
            val grants = rig.peer.prebuilt(Http2Peer.WINDOW_UPDATE, stream = 1, bytes = CHUNK_BYTES, count = 1)
            val body = rig.exchange.body
            // One write more than the grants let through: the writer is still waiting when the last window ends. Were it to end inside
            // that window, its last write would not wait again and the window would measure one suspension less than the others.
            val total = WARM_UP + AllocationWindows.WINDOWS * ROUNDS + 1
            var measured = Long.MAX_VALUE
            var writes = 0
            val writer =
                launch(Dispatchers.Unconfined) {
                    repeat(total) {
                        payload.position(0)
                        payload.setLimit(CHUNK_BYTES)
                        body.write(payload).fold({ writes++ }, { fail("write failed: $it") })
                    }
                }
            // Each grant resumes the writer, inline on this thread, which writes the next chunk and waits again.
            repeat(WARM_UP) {
                grants.position(0)
                rig.peer.feed(grants)
                rig.peer.discard()
            }
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    grants.position(0)
                    rig.peer.feed(grants)
                    rig.peer.discard()
                }
                measured = minOf(measured, AllocationWindows.allocatedBytes() - before)
            }
            writer.cancelAndJoin()
            println("[h2 write waiting] ${measured.toDouble() / ROUNDS} B a write that waited for the window ($writes writes)")
            assertTrue(
                measured <= SUSPENDED_WRITE_MAX_BYTES * ROUNDS,
                "a write that waits for the window allocates ${measured.toDouble() / ROUNDS} B, over the $SUSPENDED_WRITE_MAX_BYTES B a suspended call needs",
            )
            rig.exchange.reset(
                com.ditchoom.http.h2
                    .H2StreamCode(com.ditchoom.http.h2.H2Code.Cancel),
            )
        }

    @Test
    fun anExchangeOnAWarmConnectionAllocatesWhatItsHandlesAndHeadCost() =
        runBlocking {
            val connection = connection(window = 1L shl 20)
            val get = request(Method.Get)
            val total = WARM_UP + AllocationWindows.WINDOWS * ROUNDS
            // Each stream's whole response, built before anything is measured.
            val responses = Array(total) { connection.peer.response(stream = 2 * it + 1, bytes = CHUNK_BYTES) }
            var next = 0
            var seen = 0
            repeat(WARM_UP) {
                val call = connection.connection.send(get).fold({ it }, { fail("no stream: $it") })
                connection.peer.feed(responses[next++])
                call.response().fold({ r ->
                    r.body.read(atLeast = 1) { skip() }.fold({ seen++ }, { fail("no bytes: $it") })
                    r.close()
                }, { fail("$it") })
                connection.peer.discard()
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    val call = connection.connection.send(get).fold({ it }, { fail("no stream: $it") })
                    connection.peer.feed(responses[next++])
                    call.response().fold({ r ->
                        r.body.read(atLeast = 1) { skip() }.fold({ seen++ }, { fail("no bytes: $it") })
                        r.close()
                    }, { fail("$it") })
                    connection.peer.discard()
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println("[h2 exchange] ${best.toDouble() / ROUNDS} B an exchange: send, head, one chunk, close ($seen exchanges)")
            assertTrue(
                best <= EXCHANGE_MAX_BYTES * ROUNDS,
                "an exchange allocates ${best.toDouble() / ROUNDS} B, over the pinned $EXCHANGE_MAX_BYTES B",
            )
        }

    private class Connected(
        val peer: Http2Peer,
        val connection: Http2Connection,
    )

    private suspend fun connection(window: Long): Connected {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val opened = kotlinx.coroutines.CompletableDeferred<Outcome<Http2Connection>>()
        CoroutineScope(Dispatchers.Unconfined).launch {
            opened.complete(
                owner.connectHttp2(OnTheProcessClock(net), example, Http2Options.Default.withDispatcher(Dispatchers.Unconfined)),
            )
        }
        val peer = Http2Peer(net.open())
        peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to window)
        return Connected(peer, opened.await().fold({ it }, { fail("no connection: $it") }))
    }

    private companion object {
        const val CHUNK_BYTES = 64
        const val CHUNKS = 64
        const val ROUNDS = 8
        const val WARM_UP = 400

        /**
         * What a write that waits for the window allocates when the writer and the lane that resumes it share a thread: exactly 240 B,
         * seven objects, found with JFR's in-new-TLAB allocation events (2 KiB TLABs, `-Xint`, 100,000 writes, the phase shifted by an
         * allocation of varying size so every object is sampled; the count is the same under C1 and C2):
         *  - `TunnelPipe$lentWrite$1`, 48 B: the continuation of our suspend function that really suspends (ours, unavoidable once it waits);
         *  - `CancellableContinuationImpl`, 48 B: `suspendCancellableCoroutine` in `Signal.await` (kotlinx);
         *  - `DispatchedContinuation`, 48 B: `intercepted()` of that continuation on the writer's dispatcher (kotlinx);
         *  - `ChildContinuation`, 32 B: `installParentHandle`, which hangs the wait under the writer's Job (kotlinx);
         *  - `CompletedContinuation`, 32 B: `Signal.raise` resuming with `again`, the handler that re-raises when a resumed waiter was
         *    cancelled (ours; dropping it would lose a raise to a cancelled waiter, so it stays);
         *  - `CancelHandler$UserSupplied`, 16 B: kotlinx wrapping the `left` handler of `Signal.park`;
         *  - `CancellableContinuationImpl$$Lambda`, 16 B: kotlinx's own indy lambda of the cancellable continuation.
         * Feeding the grant alone, with no writer waiting, allocates 0 B. The 216 this gate once held was a measurement artifact: its
         * writer ended inside the last window, so that window's final write did not wait again and read 192 B less, and "the smallest
         * window" took it; a run where the writer ended elsewhere failed on every window with this same 240.
         */
        const val SUSPENDED_WRITE_MAX_BYTES = 240L

        /**
         * What one exchange allocates once warm: the stream's handles, its lane object and pipe, the response and its head copy.
         * 3,640 B: 8 B over the 3,632 before, for the pipe's one stored field (the end its direction had when the lane let go of a piece),
         * so that a written piece is not reported as failed when a reset arrives before the writer runs again.
         */
        const val EXCHANGE_MAX_BYTES = 3_640L
        const val KEPT_CHUNK_MAX_BYTES = 288L
    }
}
