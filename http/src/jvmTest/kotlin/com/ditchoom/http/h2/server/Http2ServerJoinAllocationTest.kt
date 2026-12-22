@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.read
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What an exchange costs on a connection that carries one request after another, each with a body its reader joins across two pieces
 * (so each takes a buffer from the connection's staging pool, and the connection's last stream closing empties that pool): the
 * buffer itself and nothing of a pool's structure, which the connection keeps.
 */
class Http2ServerJoinAllocationTest {
    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

    @Test
    fun anExchangeWhoseBodyIsJoinedOnAWarmConnectionAllocatesTheBufferAndNoPool() =
        runBlocking {
            val net = VirtualTransport(VirtualClock())
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
            val exchanges = Channel<ServerExchangeHandle>(Channel.UNLIMITED)
            val options = Http2ServerOptions.Default.withDispatcher(Dispatchers.Unconfined).withWorkers(Dispatchers.Unconfined)
            CoroutineScope(Dispatchers.Unconfined).launch {
                owner.serveHttp2(net, options) {
                    exchanges.send(this as ServerExchangeHandle)
                    awaitCancellation()
                }
            }
            val peer = Http2ClientPeer(net.open())
            peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to (1L shl 20))
            peer.windowUpdate(0, 1 shl 20)
            val total = WARM_UP + AllocationWindows.WINDOWS * ROUNDS
            val requests = Array(total) { peer.prebuiltPost(stream = 2 * it + 1, pieces = 2, bytes = PIECE_BYTES) }
            var next = 0

            suspend fun one() {
                peer.feed(requests[next++])
                val exchange = exchanges.tryReceive().getOrNull() ?: fail("no exchange was handed out")
                val lane = exchange.lane
                exchange.request.body
                    .read(atLeast = 2 * PIECE_BYTES) { skip() }
                    .fold({ }, { fail("no bytes: $it") })
                if (!lane.answer(ok, MessageContent.None)) fail("already answered")
                peer.discard()
                peer.discard()
                lane.release()
            }
            repeat(WARM_UP) { one() }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) { one() }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println(
                "[h2 server joined exchange] ${best.toDouble() / ROUNDS} B an exchange whose body is joined: request head, join, head-only answer",
            )
            assertTrue(
                best <= JOINED_EXCHANGE_MAX_BYTES * ROUNDS,
                "a joined exchange allocates ${best.toDouble() / ROUNDS} B, over the pinned $JOINED_EXCHANGE_MAX_BYTES B",
            )
        }

    private companion object {
        const val PIECE_BYTES = 64
        const val ROUNDS = 8
        const val WARM_UP = 400
        const val JOINED_EXCHANGE_MAX_BYTES = 8_448L
    }
}
