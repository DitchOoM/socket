@file:OptIn(InternalSocketApi::class, kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import platform.posix.AF_INET
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.connect
import platform.posix.fcntl
import platform.posix.memset
import platform.posix.sockaddr_in
import platform.posix.socket
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A real engine (Network.framework on Apple, the epoll loop on Linux) enforces the connect timeout, against a destination on
 * this machine that stays silent by construction, so no outside network decides the outcome. The shape of the outcome is
 * `ConnectShapeTests` in virtual time.
 *
 * Silent by construction, per kernel: Darwin drops the SYN sent to a loopback port that is bound and never listens; Linux
 * answers that with a reset, so there a listener with a backlog of 0 whose queue holds a connection drops it.
 */
class ConnectTimeoutRealNativeTests {
    @Test
    fun aDialNothingAnswersEndsAtItsConnectTimeoutAsATimeout() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val linux = Platform.osFamily == OsFamily.LINUX
            val silent = RawListener.open(if (linux) 0 else null)
            val fillers = ArrayList<Int>()
            try {
                if (linux) {
                    fillers += connectWithoutWaiting(silent.port)
                    // Only a queue that is full makes the listener silent.
                    silent.awaitQueued()
                }
                val config = TransportConfig.Default.leaked().withConnectTimeout(1.seconds)
                val why = assertIs<Unreachable>(dialFailure("127.0.0.1", silent.port, config))
                val timeout = assertIs<TransportFailure.Timeout.Connect>(why.why, "was ${why.why}")
                assertEquals(1.seconds, timeout.deadline)
            } finally {
                fillers.forEach { platform.posix.close(it) }
                silent.close()
            }
        }

    /** Starts a connect to 127.0.0.1:[port] and returns at once with its socket (open until closed): it fills a listener's queue. */
    private fun connectWithoutWaiting(port: Int): Int {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        check(fd >= 0)
        fcntl(fd, F_SETFL, O_NONBLOCK)
        memScoped {
            val address = alloc<sockaddr_in>()
            memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
            address.sin_family = AF_INET.convert()
            address.sin_addr.s_addr = LOOPBACK
            address.sin_port = (((port and 0xFF) shl 8) or ((port shr 8) and 0xFF)).convert()
            connect(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert())
        }
        return fd
    }
}
