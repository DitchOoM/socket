package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.echoStream
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** The tests' echo server serves a stream until its peer ends it: a caller that pauses, however long, is answered when it goes on. */
class EchoAfterQuietVirtualTests {
    private val neverIdle =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout(IdleTimeout.Never)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aStreamThatWasQuietForMinutesIsStillEchoed() =
        VirtualPair.with(neverIdle) { pair ->
            val serverSide = pair.accept()
            val served = launch { echoStream(serverSide.acceptStream()) }
            val (send, receive) =
                pair.client.connection
                    .public()
                    .open()
                    .getOrElse { error("no stream: $it") }
            val echoed = ArrayList<Int>()

            suspend fun echo(value: Int) {
                send.write { writeByte(value.toByte()) }.fold({ }, { error("$value was not sent: $it") })
                receive.read { echoed += readByte().toInt() }.fold({ }, { error("no echo of $value: $it") })
            }

            launch { echo(1) }
            pair.runUntil { echoed.size == 1 }
            pair.runFor(5.minutes)
            launch {
                echo(2)
                send.closeWrite().fold({ }, { error("not finished: $it") })
            }
            pair.runUntil { served.isCompleted }
            assertEquals(listOf(1, 2), echoed)
        }
}
