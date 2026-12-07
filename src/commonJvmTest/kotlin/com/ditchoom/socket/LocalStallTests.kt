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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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

    /**
     * The stall began after the read was waiting and had ended by the time the caller learned of the timeout: the
     * deadline fired late, on the loop, as soon as the stall let it, and the stall is Seen from that fire alone.
     */
    @Test
    fun aStallThatEndedBeforeTheTimeoutWasReportedIsSeen() {
        jvmTcpTransport = JvmTcpTransport.OwnedLoop
        val stall =
            withPair { client ->
                val read = CoroutineScope(Dispatchers.IO).async { runCatching { client.read(READ) } }
                // The read is waiting on its loop (a free loop answers in microseconds); then the loop stalls past its deadline.
                delay(100.milliseconds)
                val blocked = CountDownLatch(ChannelLoopGroup.shared.size)
                repeat(ChannelLoopGroup.shared.size) {
                    ChannelLoopGroup.shared.next().submit(
                        object : LoopTask() {
                            override fun run(loop: ChannelLoop) {
                                blocked.countDown()
                                Thread.sleep(BLOCK.inWholeMilliseconds)
                            }

                            override fun gone(end: LoopStopped) = blocked.countDown()
                        },
                    )
                }
                blocked.await()
                delay(BLOCK + SLACK)
                // Reported after the stall ended: nothing is running late now.
                assertIs<SocketTimeoutException>(read.await().exceptionOrNull()).localStall
            }
        val seen = assertIs<LocalStall.Observed.Seen>(stall)
        assertTrue(seen.worst >= SLACK, "the deadline fired late by the rest of the stall: ${seen.worst}")
    }

    @Test
    fun aSilentPeerWithTheLoopFreeIsNone() {
        jvmTcpTransport = JvmTcpTransport.OwnedLoop
        // The claim is about a free loop, not a cold one: on a slow Windows runner the first timed-out read of the
        // JVM (class loading and interpretation on the loop thread) fired >= 50 ms late and was truthfully Seen
        // (run 47814934511, the class's first test). One unmeasured timeout first, so the measured one runs warm.
        stallOf(READ)
        val stall = stallOf(READ)
        assertIs<LocalStall.Observed.None>(stall, "a free, warm loop reported $stall")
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
