package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [TlsPeerRulesTests.aCloseWriteToAPeerThatSaidGoodbyeAndClosedIsDone] with its order forced: the peer's descriptor is gone before our
 * close_notify, so the kernel answers that with a reset before our FIN is asked for.
 */
class LinuxCloseWriteAfterGoodbyeTests {
    private val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)

    @Test
    fun aCloseWriteToAPeerWhoseSocketIsGoneIsDone() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val closed = CompletableDeferred<Unit>()
            withTlsServer(
                LinuxCloseWriteAfterGoodbyeTests::class,
                at = IpAddress("::1"),
                config = config.withWritePolicy(Deadline.Within(50.milliseconds)),
                handler = {
                    close()
                    closed.complete(Unit)
                },
            ) { port ->
                val client =
                    TcpConnection
                        .connect(Dial("::1", port), config, tls = TlsConfig.Insecure)
                        .orReturn { error("no connection: $it") }
                try {
                    assertEquals<Any?>(End.PeerFinished, client.read(Deadline.Within(10.seconds)) { }.fold({ "bytes" }, { it }))
                    closed.await()
                    IoUringManager.awaitClosesEnded()
                    assertEquals<Any?>("done", client.closeWrite().fold({ "done" }, { it }))
                } finally {
                    client.close()
                }
            }
        }
}
