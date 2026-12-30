@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, com.ditchoom.sansio.ShowsSecrets::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.coroutineScope
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What an HTTP/3 connection tells its observer: who opened, answered, reset and stopped each stream, and the connection's own events. */
class Http3ObservedTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val secret = "hunter2-session-token"
    private val queryValue = "needle-in-the-query"
    private val headerValue = "pencil-in-the-header"

    private fun watched(told: ToldFacts) = h3Watch(told.config)

    private fun streamOn(
        id: Long,
        watch: HttpWatch,
        peer: com.ditchoom.http.h3.OwnedStream = StalledStream(prefix = listOf(1, 2)),
    ) = H3Stream.both(FakeStream(id, peer), FixtureBuffers, TransportConfig.Default, watch)

    @Test
    fun withNoObserverTheConnectionBuildsNoWatch() {
        assertSame(HttpWatch.Off, h3Watch(TransportConfig.Default))
        assertSame(HttpWatch.Off, QuicLink(FakeQuicConnection(), TransportConfig.Default).watch)
    }

    @Test
    fun aResetWeSendTellsItsCodeAndWhyOnce() =
        recordedTest {
            val told = ToldFacts()
            val stream = streamOn(4, watched(told))
            stream.reset(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            stream.reset(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            val fact = told.next<StreamResetByUs>()
            assertEquals(QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED), fact.code)
            assertEquals(ResetWhy.Cancelled, fact.why)
            assertIs<Where.Stream>(fact.at)
            assertEquals(4L, fact.at.id)
            assertTrue("H3_REQUEST_CANCELLED" in fact.toString(), fact.toString())
            assertTrue("Cancelled" in fact.toString(), fact.toString())
            assertEquals(Level.Warning, fact.level)
            assertEquals(1, told.all().count { it is StreamResetByUs })
        }

    @Test
    fun aStopWeSendTellsItsCodeAndWhy() =
        recordedTest {
            val told = ToldFacts()
            val stream = streamOn(8, watched(told))
            stream.reset(Http3ErrorCode.REQUEST_REJECTED, ResetWhy.HoldsFull)
            val fact = told.next<StreamStoppedByUs>()
            assertEquals(QuicAppErrorCode(Http3ErrorCode.REQUEST_REJECTED), fact.code)
            assertEquals(ResetWhy.HoldsFull, fact.why)
            assertTrue("HoldsFull" in fact.toString(), fact.toString())
        }

    @Test
    fun aResetTheStreamsPeerSentIsToldOnceWithItsCode() =
        recordedTest {
            val told = ToldFacts()
            val peer = ScriptedPeer(emptyList(), PeerEnd.Reset(Http3ErrorCode.REQUEST_CANCELLED))
            val stream = streamOn(0, watched(told), peer)
            repeat(
                2,
            ) {
                runCatching {
                    stream.reading {
                        stream.readNextKeeping(
                            com.ditchoom.quic.ReadAtLeast.Any,
                            stream.begins(kotlin.time.Duration.parse("5s")),
                        )
                    }
                }
            }
            val fact = told.next<StreamResetByPeer>()
            assertEquals(QuicAppErrorCode(Http3ErrorCode.REQUEST_CANCELLED), fact.code)
            assertEquals(1, told.all().count { it is StreamResetByPeer })
        }

    @Test
    fun aStopTheStreamsPeerSentIsToldOnceWithItsCode() =
        recordedTest {
            val told = ToldFacts()
            val quic = FakeStream(4, StalledStream(prefix = listOf(1, 2)))
            quic.send.refuseWith =
                com.ditchoom.quic.Gone
                    .PeerStopped(QuicAppErrorCode(0x10c))
            val stream = H3Stream.both(quic, FixtureBuffers, TransportConfig.Default, watched(told))
            val bytes = FixtureBuffers.allocate(3.bytes).also { it.resetForRead() }
            repeat(2) { runCatching { stream.send(bytes, Bytes, SendEnd.More, stream.writePolicy) } }
            val fact = told.next<StreamStoppedByPeer>()
            assertEquals(QuicAppErrorCode(0x10cL), fact.code)
            assertEquals(1, told.all().count { it is StreamStoppedByPeer })
        }

    @Test
    fun aRequestIsToldWithItsTargetAndNeverItsQueryValuesOrHeaderValuesOrCredentials() =
        recordedTest {
            val told = ToldFacts()
            val watch = watched(told)
            val stream = streamOn(0, watch)
            watch.requestStarted(H3Role.Client, stream, sectionOf(requestFields()))
            val fact = told.next<RequestStarted>()
            val text = fact.toString()
            assertTrue("GET" in text && "h.test" in text && "/search" in text, text)
            for (hidden in listOf(secret, queryValue, headerValue, "x-trace")) {
                if (hidden ==
                    "x-trace"
                ) {
                    assertTrue(hidden in text, "a header name is shown: $text")
                } else {
                    assertFalse(hidden in text, "$hidden is in: $text")
                }
            }
        }

    @Test
    fun underEverythingTheSameRequestShowsItsValues() =
        recordedTest {
            val told = ToldFacts()
            val everything = ToldFacts(everything = true)
            val watch = h3Watch(everything.config)
            watch.requestStarted(H3Role.Client, streamOn(0, watch), sectionOf(requestFields()))
            val text = everything.next<RequestStarted>().toString()
            assertTrue(queryValue in text && headerValue in text, text)
            assertTrue(told.all().isEmpty())
        }

    private fun requestFields() =
        listOf(
            QpackHeaderField(":method", "GET"),
            QpackHeaderField(":scheme", "https"),
            QpackHeaderField(":authority", "h.test"),
            QpackHeaderField(":path", "/search?q=$queryValue&token=$secret"),
            QpackHeaderField("x-trace", headerValue),
            QpackHeaderField("authorization", "Bearer $secret"),
        )

    @Test
    fun aSettingsFrameAndAGoAwayAreToldByTheConnection() =
        recordedTest {
            coroutineScope {
                val told = ToldFacts()
                val control =
                    peerStream(
                        3,
                        OpenCriticalStream(
                            listOf(Http3StreamType.CONTROL.toInt()) +
                                H3Wire.frame(Http3Frame.Settings(emptyList())) +
                                H3Wire.frame(Http3Frame.GoAway(8)),
                        ),
                    )
                val connection = bootstrapClient(this, FakeQuicConnection(uniSinks(2, 6, 10), incoming = listOf(control)), told.config)
                val goAway = told.next<GoAwayReceived>()
                assertEquals(GoAwayId(8L), goAway.id)
                assertEquals(H3Role.Client, goAway.role)
                assertTrue("GoAwayReceived" in goAway.toString() || "id" in goAway.toString(), goAway.toString())
                assertIs<SettingsReceived>(told.next<SettingsReceived>())
                assertEquals(goAwayOf(8L), connection.goAway.value)
            }
        }

    @Test
    fun aRequestAndItsAnswerAreToldByTheClient() =
        recordedTest {
            coroutineScope {
                val told = ToldFacts()
                val answer = ScriptedPeer(listOf(H3Wire.headers(":status" to "204")))
                val bidi = FakeStream(0, answer)
                val control = H3Wire.control(3)
                val quic = FakeQuicConnection(uniSinks(2, 6, 10), incoming = listOf(control), bidi = ArrayDeque(listOf(bidi)))
                val connection = bootstrapClient(this, quic, told.config)
                connection
                    .request(
                        Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/a?q=$queryValue")),
                    ).close()
                val started = told.next<RequestStarted>()
                val answered = told.next<RequestAnswered>()
                assertEquals(204, answered.status)
                assertEquals(started.at, answered.at)
                assertFalse(queryValue in started.toString(), started.toString())
            }
        }
}
