@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.h1.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1Refused
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.Http1
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.serving.ServingOptions
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.transport
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A served HTTP/1.1 connection pumped over a [FakeNetwork]: what depends on how much its link takes, and when. In virtual time. */
class Http1ServerNetworkTest {
    private inner class Rig(
        private val test: TestScope,
        settings: H1ServerSettings = H1ServerSettings.Default,
        private val onRequest: suspend ServerExchange.(FakeTcpConnection) -> Responded,
    ) {
        private val net = FakeNetwork(test)
        private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        private val config = net.config(TransportConfig.Default.leaked().observe(AllLayers.Warning, recorder))
        private val thread = StandardTestDispatcher(test.testScheduler)
        private val options =
            Http1ServedOptions(
                settings,
                ServingOptions(Deadline.Within(60.seconds), Deadline.UntilClosed, Deadline.Within(60.seconds), thread),
            )

        init {
            net.host("server.test") {
                launch {
                    net
                        .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = config) {
                            serve {
                                val link = this as FakeTcpConnection
                                ConnectionScope(test.backgroundScope, config)
                                    .serveHttp1(transport(config), options) { onRequest(link) }
                                    .let { }
                            }
                        }.let { }
                }
            }
        }

        fun facts() = recorder.recording().of(Http1).map { it.fact }

        /** Sends [text] on a connection of its own; what comes back until the server's end, and how that was. */
        suspend fun ask(text: String): Pair<String, End> {
            val heard = StringBuilder()
            val end =
                net
                    .connectTcp(Dial("server.test", 80), ClientTls.Plaintext) {
                        // The server may have cut the connection already: what it said is read all the same.
                        write { writeText(text) }.fold({}, { })
                        readEach { heard.append(readString()) }
                    }.fold({ it }, { fail("no connection: $it") })
            return heard.toString() to end
        }

        /** As [ask], for one chunked answer of a connection that stays: until its last chunk, or how the connection ended before it. */
        suspend fun askOnce(text: String): Pair<String, List<Failure>> {
            val heard = StringBuilder()
            val ends = ArrayList<Failure>()
            net
                .connectTcp(Dial("server.test", 80), ClientTls.Plaintext) {
                    write { writeText(text) }.fold({}, { fail("not written: $it") })
                    while (ends.isEmpty() && !heard.endsWith(LAST_CHUNK)) read { heard.append(readString()) }.fold({}, { ends += it })
                }.fold({ }, { fail("no connection: $it") })
            return heard.toString() to ends
        }
    }

    private val bye = "GET / HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n"

    /** A head larger than the 16 KiB a link's output is staged in goes out whole, and so do trailers. */
    @Test
    fun aHeadLargerThanTheOutputsRoomGoesOut() =
        runTest {
            val large = "v".repeat(60_000)
            val rig =
                Rig(this) {
                    interim(
                        com.ditchoom.http.ResponseHead(Status(103), request.head.version, fieldsOf("x-early" to large)),
                    ).fold({}, { fail("$it") })
                    respond(Status.Ok, fieldsOf("x-large" to large)) {
                        write { writeText("body") }.fold({}, { fail("$it") })
                        closeWrite(fieldsOf("x-late" to large)).fold({}, { fail("$it") })
                    }
                }
            assertEquals(
                "HTTP/1.1 103 Early Hints\r\nx-early: $large\r\n\r\n" +
                    "HTTP/1.1 200 OK\r\nx-large: $large\r\ntransfer-encoding: chunked\r\nconnection: close\r\n\r\n" +
                    "4\r\nbody\r\n0\r\nx-late: $large\r\n\r\n" to End.PeerFinished,
                rig.ask(bye),
            )
        }

    private fun ServerExchange.large(
        link: FakeTcpConnection,
        ended: CompletableDeferred<Pair<List<Failure>, Long>>,
    ): suspend () -> Responded =
        {
            respond(Status.Ok, Fields.Empty) {
                link.stallSends()
                val whys = ArrayList<Failure>()
                repeat(CONTENT / BLOCK.length) { if (whys.isEmpty()) write { writeText(BLOCK) }.fold({}, { whys += it }) }
                ended.complete(whys to 0L)
            }
        }

    @Test
    fun aClientThatTakesNothingIsCutAndTheHandlerAndTheObserverHearWhy() =
        runTest(timeout = 60.seconds) {
            val ended = CompletableDeferred<Pair<List<Failure>, Long>>()
            val rig = Rig(this) { link -> large(link, ended)() }
            val asking = async { rig.ask(bye) }
            val why = ended.await().first.single()
            assertTrue(currentTime in 60_000L..75_000L, "cut after $currentTime ms")
            assertEquals(LossKind.CallSilent, assertIs<End.Lost>(why).why)
            assertEquals(
                LossKind.CallSilent,
                assertIs<End.Lost>(
                    rig
                        .facts()
                        .filterIsInstance<H1Refused>()
                        .single()
                        .refusal,
                ).why,
            )
            assertTrue(asking.await().second !is End.PeerFinished, "the client does not take the part for the whole")
        }

    /** The wait for an idle connection is short here, and does not run while the client still takes the end of its answer. */
    @Test
    fun aClientThatTakesOnePieceEveryFiftySecondsIsServedToTheEnd() =
        runTest(timeout = 60.seconds) {
            val links = CompletableDeferred<FakeTcpConnection>()
            val ended = CompletableDeferred<Pair<List<Failure>, Long>>()
            val rig =
                Rig(this, H1ServerSettings.Default.withIdleWait(Deadline.Within(5.seconds))) { link ->
                    links.complete(link)
                    large(link, ended)()
                }
            val asking = async { rig.askOnce("GET / HTTP/1.1\r\nHost: h\r\n\r\n") }
            val link = links.await()
            while (!asking.isCompleted) {
                delay(50.seconds)
                link.resumeSends()
                link.stallSends()
            }
            val (heard, ends) = asking.await()
            assertEquals(emptyList(), ends)
            assertEquals(CONTENT, heard.count { it == 'x' })
            assertTrue(currentTime > 5.minutes.inWholeMilliseconds)
        }

    /** A part of a chunk is out when the write's own bound passes: nothing can follow it, so the client sees a cut. */
    @Test
    fun aWriteWhoseBoundPassesPartWayNeverEndsAPartOfAnAnswer() =
        runTest(timeout = 60.seconds) {
            val whys = CompletableDeferred<Failure>()
            val rig =
                Rig(this) { link ->
                    respond(Status.Ok, Fields.Empty) {
                        link.stallSends()
                        write(
                            Deadline.Within(3.seconds),
                        ) { writeText("x".repeat(256 * 1024)) }.fold({ fail("written") }, { whys.complete(it) })
                        link.resumeSends()
                    }
                }
            val (heard, end) = rig.ask(bye)
            assertIs<DeadlinePassed>(whys.await())
            assertTrue(!heard.endsWith("0\r\n\r\n") && end !is End.PeerFinished, "$end after ${heard.takeLast(20)}")
        }

    /** What comes behind a request that may switch protocols waits for its answer, and is not collected without end meanwhile. */
    @Test
    fun aClientThatFloodsBehindAnUpgradeIsCut() =
        runTest(timeout = 60.seconds) {
            val rig = Rig(this) { awaitCancellation() }
            val (_, end) = rig.ask("GET / HTTP/1.1\r\nHost: h\r\nUpgrade: x\r\nConnection: upgrade\r\n\r\n" + "a".repeat(1024 * 1024))
            assertTrue(end !is End.PeerFinished, "$end")
            assertTrue(currentTime < 1_000, "cut for what it sent, not for a wait: $currentTime ms")
        }

    private companion object {
        val BLOCK = "x".repeat(16 * 1024)
        const val CONTENT = 1024 * 1024
        const val LAST_CHUNK = "\r\n0\r\n\r\n"
    }
}
