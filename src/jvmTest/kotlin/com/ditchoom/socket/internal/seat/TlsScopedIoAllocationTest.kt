package com.ditchoom.socket.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.connect
import com.ditchoom.socket.read
import com.ditchoom.socket.send
import com.ditchoom.socket.testServerTlsContext
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A round trip over TLS on the owned loop, with the scoped verbs and with the read and write they replace: the scoped one
 * allocates no more. Counted over every thread but the peer's. A read that waits allocates more than one that finds its
 * bytes there, so in the rounds counted the peer answers late ([LATE_NANOS]) and every read waits. `jvmAllocationC1Test` runs this with C2 off as well.
 */
class TlsScopedIoAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Volatile
    private var peerAnswers = PeerAnswers.AtOnce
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
                                if (peerAnswers == PeerAnswers.Late) LockSupport.parkNanos(LATE_NANOS)
                                socket.getOutputStream().write(bytes, 0, n)
                            }
                        }
                    }
                ClientSocket
                    .connect(LOOPBACK, server.localPort, TransportConfig.Default.withTls(TlsConfig.Insecure)) {
                        compare(this, peer.threadId())
                    }.orReturn { error("no connection: $it") }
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
        peerAnswers = PeerAnswers.Late
        repeat(ROUNDS) {
            owned += allocated(peer) { ownedRound(socket) }
            scoped += allocated(peer) { scopedRound(socket) }
        }
        println("TlsScopedIoAllocationTest: bytes a round trip, owned $owned, scoped $scoped")
        assertTrue(median(scoped) <= median(owned), "bytes a round trip: scoped $scoped, owned $owned")
    }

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

    private enum class PeerAnswers { AtOnce, Late }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val MESSAGE = 64
        const val TRIPS = 500
        const val WARM_UP = 40
        const val ROUNDS = 10

        /** Far longer than the client takes from its send to its read's wait. */
        const val LATE_NANOS = 1_000_000L
    }
}
