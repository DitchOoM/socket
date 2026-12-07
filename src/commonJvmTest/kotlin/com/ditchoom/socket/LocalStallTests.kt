@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket

import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.ChannelLoopGroup
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.LoopTask
import com.ditchoom.socket.nio.seat.JvmTcpTransport
import com.ditchoom.socket.nio.seat.jvmTcpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A read that times out says whether this process stalled: a loop thread blocked past the read's deadline is
 * [LocalStall.Observed.Seen], a peer that is silent while the loop runs free is [LocalStall.Observed.None], and NIO2,
 * which has no loop of ours to watch, is [LocalStall.Unsupported].
 */
class LocalStallTests {
    private var saved = JvmTcpTransport.Default
    private var savedAsync = true

    @BeforeTest
    fun remember() {
        saved = jvmTcpTransport
        savedAsync = useAsyncChannels
    }

    @AfterTest
    fun restore() {
        jvmTcpTransport = saved
        useAsyncChannels = savedAsync
    }

    private fun <T> withPair(block: suspend (client: ClientSocket) -> T): T =
        runBlocking(Dispatchers.IO) {
            withTimeout(30.seconds) {
                val listener = ServerSocket.allocate()
                val accepted = CompletableDeferred<ClientSocket>()
                val flow = listener.bind(0, "127.0.0.1")
                val acceptor = launch { flow.collect { accepted.complete(it) } }
                val client = ClientSocket.connect(listener.port(), "127.0.0.1")
                val server = accepted.await()
                try {
                    block(client)
                } finally {
                    client.close()
                    server.close()
                    listener.close()
                    acceptor.cancel()
                }
            }
        }

    private suspend fun timedOut(read: Duration): SocketTimeoutException {
        val client = pairedClient
        return assertFailsWith<SocketTimeoutException> { client.read(read) }
    }

    private lateinit var pairedClient: ClientSocket

    private fun stallOf(read: Duration): LocalStall =
        withPair { client ->
            pairedClient = client
            timedOut(read).localStall
        }

    @Test
    fun aLoopThreadBlockedPastTheReadDeadlineIsSeen() {
        jvmTcpTransport = JvmTcpTransport.OwnedLoop
        val stall =
            withPair { client ->
                pairedClient = client
                val started = CountDownLatch(ChannelLoopGroup.shared.size)
                // Every loop of the group blocks, so the one the client is seated on does, whichever it is.
                repeat(ChannelLoopGroup.shared.size) {
                    ChannelLoopGroup.shared.next().submit(
                        object : LoopTask() {
                            override fun run(loop: ChannelLoop) {
                                started.countDown()
                                Thread.sleep(BLOCK.inWholeMilliseconds)
                            }

                            override fun gone(end: LoopStopped) = started.countDown()
                        },
                    )
                }
                started.await()
                timedOut(READ).localStall
            }
        val seen = assertIs<LocalStall.Observed.Seen>(stall)
        assertTrue(seen.worst >= READ - SLACK, "the loop had been blocked for about the read's $READ: ${seen.worst}")
    }

    @Test
    fun aSilentPeerWithTheLoopFreeIsNone() {
        jvmTcpTransport = JvmTcpTransport.OwnedLoop
        assertIs<LocalStall.Observed.None>(stallOf(READ))
    }

    @Test
    fun nio2HasNoLoopOfOursToWatch() {
        jvmTcpTransport = JvmTcpTransport.Default
        useAsyncChannels = true
        assertIs<LocalStall.Unsupported>(stallOf(READ))
    }

    private companion object {
        val READ = 300.milliseconds
        val BLOCK = 1500.milliseconds
        val SLACK = 100.milliseconds
    }
}
