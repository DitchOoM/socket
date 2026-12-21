package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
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
import platform.posix.getsockname
import platform.posix.htonl
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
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

    /** A loopback port nothing listens on: bound to learn a free port, then closed. */
    private fun closedLoopbackPort(): Int =
        memScoped {
            val holder = socket(AF_INET, SOCK_STREAM, 0)
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK)
            addr.sin_port = 0.convert()
            check(bind(holder, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0)
            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            check(getsockname(holder, addr.ptr.reinterpret<sockaddr>(), len.ptr) == 0)
            val port = platform.posix.ntohs(addr.sin_port).toInt()
            close(holder)
            port
        }

    /** A non-blocking socket whose connect to a closed port has been refused, the refusal still unread. */
    private fun socketHoldingARefusal(): Int =
        memScoped {
            val fd = socket(AF_INET, SOCK_STREAM or SOCK_NONBLOCK, 0)
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK)
            addr.sin_port = platform.posix.htons(closedLoopbackPort().convert())
            val rc = connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert())
            // A non-blocking connect is in progress; the RST arrives from the loopback and parks ECONNREFUSED.
            assertEquals(-1, rc)
            assertEquals(EINPROGRESS, errno, "a non-blocking connect goes in progress")
            val fds = alloc<pollfd>()
            fds.fd = fd
            fds.events = 0
            assertTrue(poll(fds.ptr, 1u, 5000) == 1 && (fds.revents.toInt() and POLLERR) != 0, "the refusal is parked on the socket")
            fd
        }

    @Test
    fun aParkedErrorAfterAZeroCompletionIsThrownTyped() {
        val fd = socketHoldingARefusal()
        try {
            assertFailsWithFailure<TransportFailure.Connect.Refused> { throwUnlessConnected(fd, 0, dialing) }
        } finally {
            close(fd)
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
