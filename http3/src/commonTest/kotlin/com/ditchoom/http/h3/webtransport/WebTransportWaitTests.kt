@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeReceive
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.StreamFrames
import com.ditchoom.http.h3.TimedPeer
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.gaps
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.read
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private fun TestScope.timedConfig(): TransportConfig = TransportConfig.Default.leaked().withClocks(testScheduler.virtualClocks())

/** The answer to a session's CONNECT: [WebTransportRequest.answerWait], as [answerWait] sets it. */
internal class WebTransportConnectWait(
    private val answerWait: Deadline,
) : WaitSubject {
    override val name = "WebTransport client, answer to the CONNECT ($answerWait)"
    override val readsStop =
        ReadsStop.Cannot(
            "not asked yet: the rig drives the machine without a lane that can hold its receive chunks (open item of the starved-reads work)",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated("WebTransportRequest.answerWait", "How long the server's answer to the CONNECT may take once it was sent, in all")
    override val deadline = answerWait.toDuration()
    override val reads = Reads.OnePerConnection
    override val wire =
        WaitWire(
            answer = H3Wire.headers(":status" to "200"),
            content = listOf(200),
            nothing = mapOf("interim head" to H3Wire.headers(":status" to "103"), "unknown frame" to listOf(0x21, 0)),
        )

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scheduler = testScheduler
        val config = timedConfig()
        return WaitReader { _ ->
            val connection =
                FakeQuicConnection(
                    uniSinks(*clientUniIds),
                    incoming =
                        flow {
                            emit(H3Wire.control(3))
                            awaitCancellation()
                        },
                    bidi = ArrayDeque(listOf(FakeStream(0, TimedPeer(scheduler, script.gaps()), config.clock))),
                )
            coroutineScope {
                val client = bootstrapClient(this, connection, config)
                val stream = client.openRequestStream()
                try {
                    WaitAnswer.Answered(
                        listOf(client.readConnectHead(stream, Http3StreamReader(stream, StreamFrames.Message), answerWait).status),
                    )
                } catch (e: Http3TransportException) {
                    if (e.failure is Http3TransportFailure.NotNow.ReadDeadlinePassed) {
                        WaitAnswer.Passed
                    } else {
                        WaitAnswer.Ended(
                            "${e.failure}",
                        )
                    }
                }.also { coroutineContext.job.cancelChildren() }
            }
        }
    }
}

class WebTransportConnectWaitTests : WaitSuite(WebTransportConnectWait(WebTransportRequest(Authority("h.test")).answerWait)) {
    @Test
    fun aRequestWaitsFifteenSecondsForItsAnswerWhenItNamesNoOther() =
        assertEquals(15.seconds, WebTransportRequest(Authority("h.test")).answerWait.toDuration())

    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()
}

class WebTransportConnectOwnWaitTests : WaitSuite(WebTransportConnectWait(Deadline.Within(40.seconds))) {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()
}

/** A read of a session's stream that waits for three bytes. */
internal object WebTransportStreamWait : WaitSubject {
    override val name = "WebTransport stream, read(atLeast)"
    override val readsStop =
        ReadsStop.Cannot(
            "not asked yet: the rig drives the machine without a lane that can hold its receive chunks (open item of the starved-reads work)",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented = Documented.Stated("Deadline.Within (io)", "Each call waits at most [duration], in all")
    override val wire = WaitWire(answer = listOf(1, 2, 3), content = listOf(1, 2, 3), contentFrom = 0)

    override fun TestScope.open(script: PeerScript): WaitReader {
        val config = timedConfig()
        val quic = FakeReceive(3, TimedPeer(testScheduler, script.gaps()), clock = config.clock)
        val session = (testSessions(config = config).admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
        val adopted = (session.streams.adopt(RawStream.ReceiveOnly(quic)) as StreamAdoption.Adopted).stream
        val stream =
            object : com.ditchoom.webtransport.WebTransportReceiveStream {
                override val readPolicy: Deadline = Deadline.UntilClosed
                override val scopedReads: ScopedReads = NeutralReads(WebTransportReceiveStream(quic, adopted))

                override fun stop(code: WebTransportAppErrorCode) = Unit
            }
        return WaitReader { deadline ->
            stream.read(Deadline.Within(deadline), atLeast = 3) { List(remaining) { readByte().toInt() } }.fold(
                { WaitAnswer.Answered(it) },
                { if (it is DeadlinePassed) WaitAnswer.Passed else WaitAnswer.Ended("$it") },
            )
        }
    }
}

class WebTransportStreamWaitTests : WaitSuite(WebTransportStreamWait) {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()
}
