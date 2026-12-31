package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A read's deadline is its own, on a TLS link as on a plain one: the connect timeout bounds the handshake and nothing after it.
 * The connect timeout here is an hour, so a read that took it for its deadline would not return inside the test's bound; no
 * test of speed is made, only of which deadline answered.
 */
class TlsReadDeadlineTests {
    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }

    private val client =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(1.hours),
            tls = TlsConfig.Insecure,
        )

    @Test
    fun aReadOnASilentTlsPeerAnswersWithinItsOwnDeadlineNotTheConnectTimeout() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withTlsServer(TlsReadDeadlineTests::class, handler = { delay(1.hours) }) { port ->
                connectTcp(Dial(LOOPBACK, port), client) {
                    // The first read after the handshake, and a later one, each within less than the connect timeout.
                    repeat(2) {
                        val read = withTimeout(30.seconds) { read(Deadline.Within(300.milliseconds)) { skip() } }
                        read.fold({ error("a silent peer sent $it") }, { assertIs<DeadlinePassed>(it) })
                    }
                }.orReturn { error("no connection: $it") }
            }
        }
}
