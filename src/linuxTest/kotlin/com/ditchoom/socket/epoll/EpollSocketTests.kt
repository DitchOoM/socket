@file:OptIn(InternalSocketLoopApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.closeSocket
import com.ditchoom.socket.loop.ChannelLoop
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.LoopStopped
import com.ditchoom.socket.loop.LoopTask
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.AF_UNIX
import platform.posix.F_GETFD
import platform.posix.SOCK_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.closedir
import platform.posix.dup
import platform.posix.fcntl
import platform.posix.getenv
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.socketpair
import platform.posix.usleep
import platform.posix.write
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Close, cancel and descriptor reuse against a loop the test holds still, so each order is the one named. */
class EpollSocketTests {
    private val loop = ChannelLoop("epoll-socket-tests").also { it.start() }

    /** Keeps the loop inside one task until it is let go: nothing it does lands meanwhile. */
    private inner class HeldLoop {
        private val state = AtomicInt(0)

        init {
            loop.submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        state.value = 1
                        while (state.value != 2) usleep(100u)
                    }

                    override fun gone(end: LoopStopped) = Unit
                },
            )
            while (state.value != 1) usleep(100u)
        }

        fun letGo() {
            state.value = 2
        }
    }

    private class Ends(
        val fd: Int,
        val peer: Int,
    )

    private fun ends(): Ends =
        memScoped {
            val ends = allocArray<IntVar>(2)
            check(socketpair(AF_UNIX, (SOCK_STREAM or SOCK_NONBLOCK).convert(), 0, ends) == 0)
            Ends(ends[0], ends[1])
        }

    private fun isOpen(fd: Int) = fcntl(fd, F_GETFD) >= 0

    private fun send(
        fd: Int,
        text: String,
    ) = check(write(fd, text.cstr, text.length.convert()) == text.length.toLong())

    private suspend fun ClientSocket.text(): String {
        val got = assertIs<ReadResult.Data>(read(5.seconds))
        return got.buffer.readString(got.buffer.remaining(), Charset.UTF8)
    }

    private suspend fun eventually(what: () -> Boolean) = withTimeout(5.seconds) { while (!what()) delay(1) }

    /** A read waits (its seat is on the loop); then the socket is the loop's to let go of. */
    private suspend fun seated(socket: EpollAcceptedSocket) {
        assertFailsWith<com.ditchoom.socket.SocketTimeoutException> { socket.read(1.seconds / 100) }
    }

    @Test
    fun aClosedSocketsNumberIsNotReusedWhileTheLoopStillWatchesIt() =
        runBlocking {
            val ends = ends()
            val socket = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            seated(socket)
            val held = HeldLoop()
            socket.close()
            val others = List(64) { dup(ends.peer) }
            assertTrue(ends.fd !in others, "the number went to another descriptor under the loop's registration")
            assertTrue(isOpen(ends.fd))
            others.forEach { close(it) }
            held.letGo()
            eventually { !isOpen(ends.fd) }
            closeSocket(ends.peer)
        }

    @Test
    fun aCloseBeforeTheLoopSeesTheBytesFailsTheRead() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ends = ends()
            val socket = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            seated(socket)
            val read = scope.async(start = CoroutineStart.UNDISPATCHED) { socket.read(5.seconds) }
            val held = HeldLoop()
            send(ends.peer, "late")
            socket.close()
            assertFailsWith<SocketClosedException.General> { withTimeout(5.seconds) { read.await() } }
            held.letGo()
            eventually { !isOpen(ends.fd) }
            closeSocket(ends.peer)
        }

    @Test
    fun aCancelBeforeTheLoopReadsLeavesTheBytesForTheNextRead() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ends = ends()
            val socket = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            seated(socket)
            val read = scope.launch(start = CoroutineStart.UNDISPATCHED) { socket.read(5.seconds) }
            val held = HeldLoop()
            send(ends.peer, "kept")
            read.cancel()
            read.join()
            held.letGo()
            assertEquals("kept", socket.text())
            socket.close()
            closeSocket(ends.peer)
        }

    /** Bytes, then the cancel, then the reader's turn: what the loop read for it stays. */
    @Test
    fun aCancelAfterTheLoopReadLeavesTheBytesForTheNextRead() =
        runBlocking {
            val ends = ends()
            val socket = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            seated(socket)
            // On this thread: it cannot take its turn until this coroutine suspends.
            val read = launch(start = CoroutineStart.UNDISPATCHED) { socket.read(5.seconds) }
            send(ends.peer, "kept")
            usleep(50_000u)
            read.cancel()
            read.join()
            assertEquals("kept", socket.text())
            socket.close()
            closeSocket(ends.peer)
        }

    @Test
    fun aWriteTheSocketCannotTakeEndsWithTheCloseAndTheNumberGoes() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ends = ends()
            val socket = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            val big = BufferFactory.Default.allocate(8 * 1024 * 1024)
            while (big.hasRemaining()) big.writeByte(1)
            big.resetForRead()
            val write = scope.async(start = CoroutineStart.UNDISPATCHED) { socket.write(big, 30.seconds) }
            socket.close()
            assertFailsWith<SocketClosedException> { withTimeout(5.seconds) { write.await() } }
            eventually { !isOpen(ends.fd) }
            closeSocket(ends.peer)
        }

    @Test
    fun aCancelledWriteWithBytesInFlightClosesTheSocket() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ends = ends()
            val socket = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            val big = BufferFactory.Default.allocate(8 * 1024 * 1024)
            while (big.hasRemaining()) big.writeByte(1)
            big.resetForRead()
            val write = scope.launch(start = CoroutineStart.UNDISPATCHED) { socket.write(big, kotlin.time.Duration.INFINITE) }
            write.cancel()
            write.join()
            big.freeNativeMemory()
            assertEquals(false, socket.isOpen)
            eventually { !isOpen(ends.fd) }
            closeSocket(ends.peer)
        }

    /** A reader wakes its peer by a byte, over and over: one wake lost and the exchange stops. */
    @Test
    fun noWakeIsLostInALongExchange() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ends = ends()
            val a = EpollAcceptedSocket(ends.fd, loop, TransportConfig())
            val b = EpollAcceptedSocket(ends.peer, loop, TransportConfig())
            val echo =
                scope.launch {
                    while (true) {
                        val got = b.read(30.seconds) as? ReadResult.Data ?: break
                        b.write(got.buffer, 30.seconds)
                        got.buffer.freeIfNeeded()
                    }
                }
            withTimeout(60.seconds) {
                repeat(20_000) {
                    val ping = BufferFactory.Default.allocate(4)
                    ping.writeInt(it)
                    ping.resetForRead()
                    a.write(ping, 30.seconds)
                    val got = assertIs<ReadResult.Data>(a.read(30.seconds))
                    assertEquals(it, got.buffer.readInt())
                    got.buffer.freeIfNeeded()
                }
            }
            a.close()
            withTimeout(5.seconds) { echo.join() }
            b.close()
        }

    /** Every connection's descriptors go: `SOCKET_LEAK_CONNECTIONS` sets how many (200 unless set). */
    @Test
    fun noDescriptorOutlivesItsConnection() =
        runBlocking {
            val connections = getenv("SOCKET_LEAK_CONNECTIONS")?.toKString()?.toInt() ?: 200
            val server = EpollServerSocket(TransportConfig())
            val accepting = server.bind(0, "127.0.0.1", 128)
            connect(server, accepting)
            settleLoops()
            val before = openDescriptors()
            repeat(connections) { connect(server, accepting) }
            eventually { openDescriptors() <= before }
            server.close()
        }

    private suspend fun connect(
        server: EpollServerSocket,
        accepting: kotlinx.coroutines.flow.Flow<ClientSocket>,
    ) = kotlinx.coroutines.coroutineScope {
        val accepted = async { accepting.first() }
        val client = EpollClientSocket(TransportConfig())
        client.open(server.port(), "127.0.0.1")
        val peer = accepted.await()
        client.close()
        assertIs<ReadResult.End>(peer.read(5.seconds))
        peer.close()
    }

    private fun openDescriptors(): Int {
        val directory = opendir("/proc/self/fd")!!
        var count = 0
        while (readdir(directory) != null) count++
        closedir(directory)
        return count
    }
}
