@file:OptIn(InternalSocketApi::class, ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.io.LinkFailures
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The order the kernel leaves open and TLS-truncation tests tripped on: the peer's reset is on the socket before our FIN, and no
 * read has seen it. Loopback delivers an RST before the sender's `close` returns, so after the peer aborts, this socket is in
 * TCP_CLOSE and `shutdown` answers ENOTCONN (af_inet.c inet_shutdown). Our `closeWrite` answers what ended the connection: the reset.
 */
class CloseWriteAfterResetTests {
    @Test
    fun aCloseWriteAfterThePeersResetAnswersTheReset_noReadHavingSeenIt() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val listener = PlatformTcpListener.allocate()
            val accepted = listener.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val client =
                TcpConnection
                    .connect(
                        Dial("127.0.0.1", listener.port().number),
                        TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ).orReturn { error("no connection: $it") }
            try {
                val server = accepted.first()
                val clientPort = client.localPort()
                server.abort()
                // The reset is on its way until the kernel has taken this socket out of its tables (tcp_done unhashes it as it enters TCP_CLOSE): wait for
                // that, not for a time.
                withTimeout(30.seconds) { while (kernelStillListens(clientPort)) yield() }
                val answer = client.closeWrite().fold({ error("closeWrite put a FIN on a reset connection") }, { it })
                assertEquals<Failure>(LinkFailures.peerReset, answer)
            } finally {
                client.close()
                listener.close()
            }
        }

    /** Whether `/proc/net/tcp` still lists a socket on local [port]: one that has received a reset is no longer hashed there. */
    private fun kernelStillListens(port: Int): Boolean {
        val file = fopen("/proc/net/tcp", "r") ?: error("cannot read /proc/net/tcp")
        try {
            memScoped {
                val line = allocArray<kotlinx.cinterop.ByteVar>(512)
                val suffix = ":" + port.toString(16).uppercase().padStart(4, '0')
                while (fgets(line, 512, file) != null) {
                    val fields = line.toKString().trim().split(Regex("\\s+"))
                    if (fields.size > 3 && fields[1].endsWith(suffix)) return true
                }
            }
        } finally {
            fclose(file)
        }
        return false
    }
}
