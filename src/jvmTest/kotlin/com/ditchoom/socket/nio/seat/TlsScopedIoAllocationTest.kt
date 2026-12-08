package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.connectTls
import com.ditchoom.socket.read
import com.ditchoom.socket.send
import com.ditchoom.socket.testServerTlsContext
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A round trip over TLS on the owned loop, with the scoped verbs and with the read and write they replace: the scoped one
 * allocates no more. Counted over every thread but the peer's. `jvmAllocationC1Test` runs this with C2 off as well.
 */
class TlsScopedIoAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val message = BufferFactory.Default.allocate(MESSAGE).also { b -> repeat(MESSAGE) { b.writeByte(7) } }

    @Test
    fun theScopedVerbsAllocateNoMoreThanTheOnesTheyReplace() =
        runBlocking {
            testServerTlsContext().serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { server ->
                val peer =
                    thread(isDaemon = true, name = "tls-echo") {
                        server.accept().use { socket ->
                            socket.tcpNoDelay = true
                            val bytes = ByteArray(MESSAGE)
                            while (true) {
                                val n = socket.getInputStream().read(bytes)
                                if (n < 0) break
                                socket.getOutputStream().write(bytes, 0, n)
                            }
                        }
                    }
                ClientSocket.connectTls(server.localPort, LOOPBACK, TlsConfig.Insecure) { compare(it, peer.threadId()) }
            }
        }

    private suspend fun compare(
        socket: ClientSocket,
        peer: Long,
    ) {
        val owned = mutableListOf<Long>()
        val scoped = mutableListOf<Long>()
        repeat(WARM_UP) {
            ownedRound(socket)
            scopedRound(socket)
        }
        repeat(ROUNDS) {
            owned += allocated(peer) { ownedRound(socket) }
            scoped += allocated(peer) { scopedRound(socket) }
        }
        println("TlsScopedIoAllocationTest: bytes a round trip, owned ${median(owned)}, scoped ${median(scoped)}")
        assertTrue(median(scoped) <= median(owned), "bytes a round trip: scoped $scoped, owned $owned")
    }

    /**
     * Not the least: a read that finds its bytes there allocates less than one that waits, so one round whose reads waited
     * less often would set the bar for every round of the other verbs.
     */
    private fun median(rounds: List<Long>) = rounds.sorted()[rounds.size / 2]

    private suspend inline fun allocated(
        peer: Long,
        round: () -> Unit,
    ): Long {
        val before = threads.totalThreadAllocatedBytes - threads.getThreadAllocatedBytes(peer)
        round()
        return (threads.totalThreadAllocatedBytes - threads.getThreadAllocatedBytes(peer) - before) / TRIPS
    }

    @Suppress("DEPRECATION")
    private suspend fun ownedRound(socket: ClientSocket) =
        repeat(TRIPS) {
            message.resetForRead()
            socket.write(message, Duration.INFINITE)
            var got = 0
            while (got < MESSAGE) {
                val read = socket.read(Duration.INFINITE) as ReadResult.Data
                got += read.buffer.remaining()
                read.buffer.freeIfNeeded()
            }
            message.position(message.limit())
        }

    private suspend fun scopedRound(socket: ClientSocket) =
        repeat(TRIPS) {
            message.resetForRead()
            socket.send(message).fold({ }, { error("$it") })
            var got = 0
            while (got < MESSAGE) {
                socket
                    .read(ReadPolicy.UntilClosed) {
                        got += it.remaining
                        it.skip()
                    }.fold({ }, { error("$it") })
            }
            message.position(message.limit())
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MESSAGE = 64
        const val TRIPS = 500
        const val WARM_UP = 40
        const val ROUNDS = 10
    }
}
