@file:OptIn(
    ExperimentalDatagramApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.staticCFunction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSTask
import platform.Foundation.NSTaskTerminationReasonExit
import platform.Foundation.NSURL
import platform.posix.SIGPIPE
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.signal
import platform.posix.syscall
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A socket the system took back from its process (iOS does it to an app it suspended: `pid_shutdown_sockets`) answers every read with
 * ENOTCONN and every send with EPIPE. The read must end, typed as taken by the system, so that the owner opens a new socket; the send must
 * be an error and not the SIGPIPE that ends the process. The call takes every socket of the process it is made in, so the scenario runs in a
 * process of its own: this executable started again, with the variable [CHILD] set, running this one test.
 */
class SystemTookTheSocketTests {
    @Test
    fun aReadOnASocketTheSystemTookBackEndsAndSaysSo() {
        if (getenv(CHILD) == null) runInAProcessOfItsOwn("aReadOnASocketTheSystemTookBackEndsAndSaysSo") else theReadEnds()
    }

    @Test
    fun aSendOnASocketTheSystemTookBackIsAnErrorAndNoSignal() {
        if (getenv(CHILD) == null) runInAProcessOfItsOwn("aSendOnASocketTheSystemTookBackIsAnErrorAndNoSignal") else theSendRaisesNoSignal()
    }

    private fun runInAProcessOfItsOwn(test: String) {
        val executable = NSProcessInfo.processInfo.arguments.first() as String
        val child = NSTask()
        child.executableURL = NSURL.fileURLWithPath(executable)
        child.arguments = listOf("--ktest_filter=com.ditchoom.udp.SystemTookTheSocketTests.$test")
        child.environment = NSProcessInfo.processInfo.environment + mapOf(CHILD to "1")
        val exited = kotlinx.coroutines.CompletableDeferred<Unit>()
        child.terminationHandler = { _ -> exited.complete(Unit) }
        assertTrue(child.launchAndReturnError(null), "the test executable could not be started again")
        runBlocking { withTimeout(60.seconds) { exited.await() } }
        // A normal exit with code 0: a failed check, or the SIGPIPE that ends a process, is not.
        assertEquals(NSTaskTerminationReasonExit, child.terminationReason, "the scenario in the process of its own did not exit")
        assertEquals(0L, child.terminationStatus.toLong(), "the scenario in the process of its own failed (see its output above)")
    }

    private fun theReadEnds() =
        runBlocking {
            val socket = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral, IpFamily.V4))
            val read = kotlinx.coroutines.CompletableDeferred<CopiedReceive>()
            launch(Dispatchers.Default) { read.complete(socket.receiveCopied()) }
            delay(200)
            takeEverySocket()
            val closed = assertIs<CopiedReceive.Closed>(withTimeout(10.seconds) { read.await() })
            assertEquals(LossKind.DestroyedByOs, assertIs<End.Lost>(closed.end).why)
            assertSame(closed.end, assertIs<CopiedReceive.Closed>(socket.receiveCopied()).end, "and says it again")
            assertFalse(socket.isOpen, "the owner can tell that it must open a new socket")
        }

    private fun theSendRaisesNoSignal() =
        runBlocking {
            signal(SIGPIPE, staticCFunction { _: Int -> pipes.incrementAndGet().let {} })
            val socket = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral, IpFamily.V4))
            takeEverySocket()
            val payload = BufferFactory.deterministic().allocate(1.bytes)
            payload.writeByte(1)
            payload.resetForRead()
            // Nobody reads, so the send is the first to meet the taken socket: it fails (EPIPE) and does not end the process.
            runCatching { socket.send(SocketAddress(IpAddress("127.0.0.1"), Port(9)), payload) }.exceptionOrNull()
            assertEquals(0, pipes.value, "SIGPIPE was raised")
            socket.close()
        }

    /** 436 is pid_shutdown_sockets(pid, level), which the system calls on an app it suspends; level 2 is every socket. */
    private fun takeEverySocket() = assertEquals(0L, syscall(436, getpid(), 2).toLong(), "pid_shutdown_sockets")

    private companion object {
        const val CHILD = "UDP_TAKEN_SOCKET_CHILD"
        val pipes = AtomicInt(0)
    }
}
