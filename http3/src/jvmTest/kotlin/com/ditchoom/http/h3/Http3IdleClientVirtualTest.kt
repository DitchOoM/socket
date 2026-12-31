@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An HTTP/3 client at rest: its reads of the server's control and QPACK streams wait for as long as the connection lives, and the
 * server owes them nothing. So the client says nothing and idles out at its timeout, as if nobody read.
 */
class Http3IdleClientVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(IDLE) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aClientAtRestSendsNothingAndIdlesOutAtItsTimeout() =
        VirtualPair.with(options, oneWay = 20.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val core = pair.client.connection
            val client = core.public()
            // swallowed-cause-ok: the server's block ends with the connection, whose end the test reads.
            val serving = launch { runCatching { server.serveHttp3(InThePairsSteps) { respond(h3Head(Status(200), Fields.Empty)) } } }
            var status = -1
            val asking =
                launch {
                    // swallowed-cause-ok: the connection's end throws into the block, and the test reads that end itself.
                    runCatching {
                        client.overHttp3 {
                            val response =
                                request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/")))
                            response.close()
                            status = response.status.code
                            awaitCancellation()
                        }
                    }
                }
            pair.runUntil { status == 200 }
            // What the answer still sets off (acknowledgements, the session ticket) is over.
            pair.runFor(SETTLED)
            val rests = pair.now()
            val lastArrival = pair.sentBy(End.Server).last().at + pair.oneWay.inWholeNanoseconds
            pair.runUntil(within = IDLE * 3) { core.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.IdleTimeout>((core.end() as EdgeEnd.Ended).end)
            assertEquals(emptyList(), pair.sentBy(End.Client, rests).map { it.at.nanoseconds }, "the client at rest spoke")
            val idled = (pair.now() - lastArrival).nanoseconds
            assertTrue(idled in IDLE..IDLE + 1.seconds, "ended $idled after the last arrival, not at its timeout of $IDLE")
            asking.cancel()
            serving.cancel()
        }

    private companion object {
        val IDLE = 30.seconds
        val SETTLED = 1.seconds
    }
}
