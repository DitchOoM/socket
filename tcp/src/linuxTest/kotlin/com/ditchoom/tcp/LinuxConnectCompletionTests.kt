package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import platform.posix.AF_INET
import platform.posix.EINPROGRESS
import platform.posix.INADDR_LOOPBACK
import platform.posix.POLLERR
import platform.posix.SOCK_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.bind
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.htonl
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [throwUnlessConnected] is the check between a connect completing with 0 and the race crowning the socket.
 * The kernel's timing cannot be forced, so these hand it sockets whose SO_ERROR is known: one holding a
 * refused connect's error, one holding none.
 */
@OptIn(ExperimentalForeignApi::class)
class LinuxConnectCompletionTests {
    private val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 80)))

    /**
     * A loopback port nothing listens on, that this test holds: a socket bound and never listening on it refuses a connect (the kernel answers
     * with a reset), and nobody else is handed the number while [holder] is open. The system's own pick, closed, would be the next outgoing
     * connection's.
     */
    private class Refusing(
        val holder: Int,
        val port: Int,
    )

    private fun refusingPort(): Refusing =
        onAPortNoSystemHandsOut { port ->
            memScoped {
                val holder = socket(AF_INET, SOCK_STREAM, 0)
                val addr = alloc<sockaddr_in>()
                addr.sin_family = AF_INET.convert()
                addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK)
                addr.sin_port = platform.posix.htons(port.convert())
                if (bind(holder, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0) {
                    Refusing(holder, port)
                } else {
                    check(errno == platform.posix.EADDRINUSE) { "bind of port $port failed with errno $errno" }
                    close(holder)
                    null
                }
            }
        }

    /** A non-blocking socket whose connect to a port nobody listens on has been refused, the refusal still unread. */
    private fun socketHoldingARefusal(): Pair<Int, Int> =
        memScoped {
            val refusing = refusingPort()
            val fd = socket(AF_INET, SOCK_STREAM or SOCK_NONBLOCK, 0)
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK)
            addr.sin_port = platform.posix.htons(refusing.port.convert())
            val rc = connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert())
            // A non-blocking connect is in progress; the RST arrives from the loopback and parks ECONNREFUSED.
            assertEquals(-1, rc)
            assertEquals(EINPROGRESS, errno, "a non-blocking connect goes in progress")
            val fds = alloc<pollfd>()
            fds.fd = fd
            fds.events = 0
            assertTrue(poll(fds.ptr, 1u, 5000) == 1 && (fds.revents.toInt() and POLLERR) != 0, "the refusal is parked on the socket")
            fd to refusing.holder
        }

    @Test
    fun aParkedErrorAfterAZeroCompletionIsThrownTyped() {
        val (fd, holder) = socketHoldingARefusal()
        try {
            assertFailsWithFailure<TransportFailure.Connect.Refused> { throwUnlessConnected(fd, 0, dialing) }
        } finally {
            close(fd)
            close(holder)
        }
    }

    @Test
    fun aSocketWithNoParkedErrorPasses() {
        val fd = socket(AF_INET, SOCK_STREAM or SOCK_NONBLOCK, 0)
        try {
            throwUnlessConnected(fd, 0, dialing)
        } finally {
            close(fd)
        }
    }

    @Test
    fun aNegativeCompletionIsThatErrno() {
        val fd = socket(AF_INET, SOCK_STREAM or SOCK_NONBLOCK, 0)
        try {
            assertFailsWithFailure<TransportFailure.Connect.NetworkUnreachable> {
                throwUnlessConnected(
                    fd,
                    -platform.posix.ENETUNREACH,
                    dialing,
                )
            }
        } finally {
            close(fd)
        }
    }
}
