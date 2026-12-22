@file:OptIn(InternalSocketApi::class)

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
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * On every platform, the order the kernel leaves open and TLS-truncation tests tripped on: the peer's reset is on the socket before our FIN, and no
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
                awaitResetLanded(client, clientPort)
                val answer = client.closeWrite().fold({ error("closeWrite put a FIN on a reset connection") }, { it })
                assertEquals<Failure>(LinkFailures.peerReset, answer)
            } finally {
                client.close()
                listener.close()
            }
        }
}

/**
 * Returns once the peer's reset has reached [client]'s socket, with no read having been made, by what the platform itself reports:
 * Linux, the kernel's socket table; the JVM, the channel turning readable on a selector of the test's own; Node and Network.framework,
 * the connection reporting itself closed. [clientPort] is the client's local port.
 */
internal expect suspend fun awaitResetLanded(
    client: TcpConnection,
    clientPort: Int,
)
