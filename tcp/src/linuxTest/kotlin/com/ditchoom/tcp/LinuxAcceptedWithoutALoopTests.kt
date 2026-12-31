@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.posix.AF_INET
import platform.posix.F_GETFD
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.fcntl
import platform.posix.socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * An accepted descriptor whose connection cannot be made, as the process has no descriptor left and no loop runs: the listener's engine
 * closes it, plain or under TLS. The loops are the test's own, so none runs whatever ran before in this process.
 */
class LinuxAcceptedWithoutALoopTests {
    private fun closesWhatItCannotSeat(make: suspend EpollListenerEngine.(fd: Int) -> TcpConnection) =
        runTest {
            awaitDescriptorClosesEnded()
            val held = SeatedDescriptor.heldNow
            val accepted = socket(AF_INET, SOCK_STREAM or SOCK_CLOEXEC, 0)
            assertTrue(accepted >= 0)
            var openAfter = true
            val thrown =
                atDescriptorLimit(spare = 0) {
                    val engine = EpollListenerEngine(ChannelLoopGroup(1, "none-left"))
                    assertFailsWith<TransportException> { engine.make(accepted) }.also { openAfter = fcntl(accepted, F_GETFD) != -1 }
                }
            if (openAfter) close(accepted)
            assertTrue(!openAfter, "the accepted descriptor was left open, after $thrown")
            assertIs<TransportFailure.Resource.DescriptorsExhausted>(thrown.failure)
            assertEquals(held, SeatedDescriptor.heldNow)
        }

    @Test
    fun aPlainConnection() = closesWhatItCannotSeat { fd -> plain(fd, TcpConfig.Default) }

    @Test
    fun aConnectionUnderTls() {
        val tls = LinuxServerTls.of(testServerTls())
        try {
            closesWhatItCannotSeat { fd -> secured(fd, TcpConfig.Default, tls, Arrival.Unwatched) }
        } finally {
            tls.release()
        }
    }
}
