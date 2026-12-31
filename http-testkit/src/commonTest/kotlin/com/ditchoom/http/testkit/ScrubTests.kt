@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    com.ditchoom.sansio.RecordsRealBytes::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.http.Method
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordingLabel
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.RecordingSource
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.AppFiles
import com.ditchoom.testkit.app.AppRecorded
import com.ditchoom.testkit.app.AppRun
import com.ditchoom.testkit.app.HeldBack
import com.ditchoom.testkit.app.PeerScrub
import com.ditchoom.testkit.app.RawFile
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.RealBytesRefused
import com.ditchoom.testkit.app.describe
import com.ditchoom.testkit.app.recordAppOn
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Files in memory: what [com.ditchoom.testkit.app.recordApp] wrote, and where. */
private class MemoryFiles : AppFiles {
    val written = LinkedHashMap<String, PlatformBuffer>()

    override val rawDirectory: FilePath = pathOf("scratch/raw")

    override fun write(
        path: FilePath,
        bytes: ReadBuffer,
    ): Boolean {
        val copy = BufferFactory.managed().allocate(maxOf(1, bytes.remaining()).bytes)
        copy.write(bytes.slice())
        copy.resetForRead()
        written[path.text] = copy
        return true
    }
}

/** The secrets this file plants: where each one is in what the app does. */
private const val QUERY_SECRET = "QUERYSEC77"
private const val HEADER_SECRET = "HEADERSEC33"
private const val BODY_SECRET = "BODYSEC55"
private const val BASE_SECRET = "BASESEC99"
private const val ANSWER_SECRET = "ANSWERSEC88"
private const val COOKIE_SECRET = "COOKIESEC11"
private const val BEARER = "Bearer REALTOKEN-4242"

@OptIn(ExperimentalEncodingApi::class)
private val BasicLogin: String = Base64.encode("user:$BASE_SECRET".encodeToByteArray())

private val all = listOf(QUERY_SECRET, HEADER_SECRET, BODY_SECRET, BASE_SECRET, ANSWER_SECRET)

/**
 * The app: two calls that carry a secret each in the places an app puts them. Its own code is the same when it records and when
 * a test replays the file ([token] is the app's: the replay gives the scrubbed one).
 */
private suspend fun AppRun.shop(
    query: String = QUERY_SECRET,
    header: String = HEADER_SECRET,
    body: String = BODY_SECRET,
    login: String = BasicLogin,
    bearer: String = BEARER,
) {
    val owner = ConnectionScope(backgroundScope, config)
    val http = owner.http(transport(ShopOrigin.dial, ClientTls.Plaintext), ShopOrigin, settings = httpSettings)
    val _ =
        http
            .call(Route(Method.Get, ReplaySafety.Safe)) {
                path("/orders?token=$query")
                header(FieldName("authorization"), bearer)
                header(FieldName("x-trace"), header)
                header(FieldName("x-basic"), login)
            }.read(Bodies.Text)
    val _ =
        http
            .call(Route(Method.Post, ReplaySafety.Unsafe)) {
                path("/orders")
                body(Bodies.text("application/json"), "{\"card\":\"$body\"}")
            }.read(Bodies.Text)
}

private fun canned(extra: List<Pair<String, String>> = emptyList()) =
    mapOf(
        "GET /orders?token=$QUERY_SECRET" to
            Canned(body = "{\"sessionKey\":\"$ANSWER_SECRET\"}", fields = listOf("set-cookie" to "sid=$COOKIE_SECRET") + extra),
        "POST /orders" to Canned(status = 201, body = "{\"ok\":true}"),
    )

private fun contains(
    file: PlatformBuffer,
    text: String,
): Boolean {
    for (i in 0..file.limit() - text.length) {
        var same = true
        for (j in text.indices) {
            if (file[i + j] != text[j].code.toByte()) {
                same = false
                break
            }
        }
        if (same) return true
    }
    return false
}

private fun read(file: PlatformBuffer): ReadBack.Replayable =
    assertIs<ReadBack.Replayable>(RecordingFile.read(file, BufferFactory.managed()))

class ScrubTests {
    @Test
    fun plantedSecretsInAHeaderAQueryABodyAndBase64AreGoneFromTheFileTheProjectGets() =
        runTest {
            val files = MemoryFiles()
            val net = cannedNetwork(canned())
            val saved =
                assertIs<AppRecorded.Saved>(
                    recordAppOn(
                        net,
                        pathOf("src/test/recordings/orders.rec"),
                        HttpPeer.Default,
                        secrets = Secrets.of(*all.toTypedArray()),
                        files = files,
                        where = RunsWhere.Local,
                    ) {
                        shop()
                    },
                )
            val file = files.written.getValue("src/test/recordings/orders.rec")
            // The raw bytes of the session held them (the file of the first run is not kept, so say what it was: the same app, recorded raw).
            val raw = recordRaw(canned())
            for (s in (all - BASE_SECRET) + BasicLogin) assertTrue(contains(raw, s), "the raw recording holds $s")
            for (s in listOf(COOKIE_SECRET, BEARER)) assertFalse(contains(raw, s), "a credential is not even in the raw one: $s")
            for (s in all + COOKIE_SECRET + BEARER + BasicLogin) assertFalse(contains(file, s), "$s is in the file the project got")
            assertTrue(contains(file, "GET /orders?token="), "what is not secret stays")
            assertTrue(contains(file, "x-trace"), "the fields stay, their secrets do not")
            assertEquals(RecordingLabel.Scrubbed, read(file).label)
            assertTrue("authorization (1)" in saved.report, saved.report)
            assertTrue("set-cookie (1)" in saved.report, saved.report)
            assertTrue("GET " in saved.report && "201" in saved.report, saved.report)
            raw.freeNativeMemory()
        }

    @Test
    fun theScrubbedFileIsAnAppReplayFileAndTheAppRunsOnItWithTheScrubbedValues() =
        runTest {
            val files = MemoryFiles()
            val net = cannedNetwork(canned())
            val _ =
                recordAppOn(
                    net,
                    pathOf("orders.rec"),
                    HttpPeer.Default,
                    secrets = Secrets.of(*all.toTypedArray()),
                    files = files,
                    where = RunsWhere.Local,
                ) {
                    shop()
                }
            val file = files.written.getValue("orders.rec")

            fun x(s: String) = "x".repeat(s.length)
            // Answer 5: a scrubbed file needs no word from the test; the same app, with the scrubbed values, gets the recorded answers.
            replayApp(
                RecordingSource { file.also { it.position(0) } },
                HttpPeer.Default,
            ) {
                shop(x(QUERY_SECRET), x(HEADER_SECRET), x(BODY_SECRET), x(BasicLogin), x(BEARER))
                assertEquals(0, calls.unknown.size, "${calls.unknown}")
            }
        }

    @Test
    fun theSameAppRecordedTwiceWritesByteIdenticalFiles() =
        runTest {
            val secrets = Secrets.of(*all.toTypedArray())
            val first = MemoryFiles()
            val _ =
                recordAppOn(
                    cannedNetwork(canned()),
                    pathOf("orders.rec"),
                    HttpPeer.Default,
                    secrets = secrets,
                    files = first,
                    where = RunsWhere.Local,
                ) { shop() }
            // Something else ran in between: the sessions of this process are numbered on, and the file must not show it.
            val between = MemoryFiles()
            val _ =
                recordAppOn(
                    cannedNetwork(canned()),
                    pathOf("other.rec"),
                    HttpPeer.Default,
                    secrets = secrets,
                    files = between,
                    where = RunsWhere.Local,
                ) { shop() }
            val second = MemoryFiles()
            val _ =
                recordAppOn(
                    cannedNetwork(canned()),
                    pathOf("orders.rec"),
                    HttpPeer.Default,
                    secrets = secrets,
                    files = second,
                    where = RunsWhere.Local,
                ) { shop() }
            val a = first.written.getValue("orders.rec")
            val b = second.written.getValue("orders.rec")
            assertEquals(a.limit(), b.limit(), "the two files have one size")
            for (i in 0 until a.limit()) assertEquals(a[i], b[i], "the files differ at byte $i")
            assertTrue(contains(a, "session#1"), "the first session of a recording is session#1")
            val connections = read(a).connections
            assertEquals(
                listOf("session#1", "session#2"),
                List(connections.size) {
                    connections[it].session.name
                },
                "numbered from 1, in the order they opened",
            )
        }

    @Test
    fun beganIsTheWallClockOfTheRecording() =
        runTest {
            delay(5_000)
            val files = MemoryFiles()
            val net = cannedNetwork(canned())
            val _ =
                recordAppOn(
                    net,
                    pathOf("orders.rec"),
                    HttpPeer.Default,
                    secrets = Secrets.of(QUERY_SECRET),
                    files = files,
                    where = RunsWhere.Local,
                ) { shop() }
            val began = read(files.written.getValue("orders.rec")).began
            val at = assertIs<Began.At>(began)
            assertEquals(5_000L, at.epochMillis, "the network's wall clock, read when the app started")
        }

    @Test
    fun gzipAnswersCouldNotCheckAndTheProjectGetsNothing() =
        runTest {
            val files = MemoryFiles()
            val net = cannedNetwork(canned(extra = listOf("content-encoding" to "gzip")))
            val held =
                assertIs<AppRecorded.Held>(
                    recordAppOn(
                        net,
                        pathOf("src/test/recordings/orders.rec"),
                        HttpPeer.Default,
                        secrets = Secrets.of(*all.toTypedArray()),
                        files = files,
                        where = RunsWhere.Local,
                    ) {
                        shop()
                    },
                )
            val why = assertIs<HeldBack.CouldNotCheck>(held.why)
            assertTrue(why.places.any { "content-encoding gzip" in it && "response body" in it }, "${why.places}")
            // Nothing reached the project: the only write is the file of real bytes, outside it.
            assertEquals(listOf("scratch/raw/orders.rec"), files.written.keys.toList())
            assertEquals(RawFile.At(pathOf("scratch/raw/orders.rec")), held.raw)
            // And that raw file is of no use in a repository: a test refuses it unless it says RealBytes.Allow by name.
            val raw = files.written.getValue("scratch/raw/orders.rec")
            assertEquals(RecordingLabel.RealBytes, read(raw).label)
            assertFailsWith<RealBytesRefused> {
                replayApp(RecordingSource { raw.also { it.position(0) } }, HttpPeer.Default) { }
            }
            replayApp(RecordingSource { raw.also { it.position(0) } }, HttpPeer.Default, realBytes = RealBytes.Allow) { }
        }

    @Test
    fun anImageBodyCouldNotBeCheckedEither() =
        runTest {
            val files = MemoryFiles()
            val net = cannedNetwork(canned(extra = listOf("content-type" to "image/png")))
            val held =
                assertIs<AppRecorded.Held>(
                    recordAppOn(net, pathOf("a.rec"), HttpPeer.Default, files = files, where = RunsWhere.Local) { shop() },
                )
            assertTrue(assertIs<HeldBack.CouldNotCheck>(held.why).places.any { "image/png" in it })
            assertEquals(listOf("scratch/raw/a.rec"), files.written.keys.toList())
        }

    @Test
    fun anHttp2HeaderWithAPlantedSecretIsGoneAfterTheScrub() =
        runTest {
            val secret = "TOKEN-H2-4411"
            val memory = BufferFactory.managed()
            val original = recordedHttp2File(secret)
            assertTrue(contains(original, secret), "the HTTP/2 recording holds it (an HPACK literal)")
            val read = read(original)
            val done = assertIs<PeerScrub.Done>(HttpPeer.Default.scrub(read, Secrets.of(secret, "world"), memory))
            val file = done.file.encode(memory, RealBytesOnCi.Refuse)
            assertFalse(contains(file, secret))
            assertFalse(contains(file, "world"), "a secret in a body goes too")
            assertTrue(contains(file, "hello"), "what is not secret stays")
            assertEquals(RecordingLabel.Scrubbed, done.file.label)
            val exchanges = HttpExchanges.of(done.file, memory).all
            assertEquals(listOf("/items/7", "/items/8"), exchanges.map { it.request.target })
            assertEquals(
                "x".repeat(secret.length),
                exchanges[0]
                    .answer()
                    .fields
                    .single { it.name == "x-note" }
                    .value,
            )
            done.file.release()
            read.release()
            file.freeNativeMemory()
            original.freeNativeMemory()
        }

    @Test
    fun describeReadsAFileAsText() =
        runTest {
            val files = MemoryFiles()
            val net = cannedNetwork(canned())
            val _ =
                recordAppOn(
                    net,
                    pathOf("orders.rec"),
                    HttpPeer.Default,
                    secrets = Secrets.of(QUERY_SECRET),
                    files = files,
                    where = RunsWhere.Local,
                ) { shop() }
            val file = files.written.getValue("orders.rec")
            val text = describe(RecordingSource { file.also { it.position(0) } }, HttpPeer.Default)
            assertTrue(text.startsWith("socket recording SCRUBBED"), text)
            assertTrue("began 1970-01-01T00:00:00Z" in text, text)
            assertTrue("GET" in text && "/orders?token=" in text && "200" in text && "201" in text, text)
            assertFalse(QUERY_SECRET in text)
        }

    @Test
    fun aRecordingNoPeerClaimsIsHeldBackByNameAndTheProjectGetsNothing() =
        runTest {
            val files = MemoryFiles()
            val held =
                assertIs<AppRecorded.Held>(
                    recordAppOn(cannedNetwork(canned()), pathOf("p.rec"), ClaimsNothing, files = files, where = RunsWhere.Local) { shop() },
                )
            val why = assertIs<HeldBack.Unclaimed>(held.why)
            assertEquals(1, why.sessions.size, "both calls share one connection")
            assertEquals(listOf("scratch/raw/p.rec"), files.written.keys.toList())
        }

    @Test
    fun nothingRecordedHoldsTheRecordingBack() =
        runTest {
            val files = MemoryFiles()
            val held =
                assertIs<AppRecorded.Held>(
                    recordAppOn(cannedNetwork(canned()), pathOf("e.rec"), HttpPeer.Default, files = files, where = RunsWhere.Local) { },
                )
            assertEquals(HeldBack.NothingRecorded, held.why)
            assertTrue(files.written.isEmpty())
        }

    @Test
    fun onACiMachineNothingIsRecordedAndTheAppDoesNotRun() =
        runTest {
            val files = MemoryFiles()
            var ran = false
            val answer =
                recordAppOn(cannedNetwork(canned()), pathOf("orders.rec"), HttpPeer.Default, files = files, where = RunsWhere.Ci) {
                    ran = true
                    shop()
                }
            assertEquals(AppRecorded.RefusedOnCi, answer)
            assertTrue(!ran && files.written.isEmpty())
        }

    /** The same session recorded and kept raw, to see what the scrub had to remove: the file of real bytes. */
    private suspend fun kotlinx.coroutines.test.TestScope.recordRaw(canned: Map<String, Canned>): PlatformBuffer {
        val files = MemoryFiles()
        val net = cannedNetwork(canned)
        // A peer that only claims: it cannot scrub, so the recording is held back raw.
        val held =
            assertIs<AppRecorded.Held>(recordAppOn(net, pathOf("raw.rec"), NoScrubPeer, files = files, where = RunsWhere.Local) { shop() })
        assertIs<HeldBack.CannotScrub>(held.why)
        return files.written.getValue("scratch/raw/raw.rec")
    }
}

/** An [HttpPeer] that claims what `Http` recorded and does not scrub it. */
private object NoScrubPeer : com.ditchoom.testkit.app.AppPeer {
    override fun plays(protocol: String): Boolean = HttpPeer.Default.plays(protocol)

    override fun start(
        file: ReadBack.Replayable,
        run: com.ditchoom.testkit.app.AppReplay,
    ) = HttpPeer.Default.start(file, run)

    override fun claim(
        sessions: List<com.ditchoom.sansio.Where.Session>,
        dialed: List<String>,
    ) = HttpPeer.Default.claim(sessions, dialed)
}

/** A peer that records nothing of what `Http` kept. */
private object ClaimsNothing : com.ditchoom.testkit.app.AppPeer {
    override fun plays(protocol: String): Boolean = false

    override fun start(
        file: ReadBack.Replayable,
        run: com.ditchoom.testkit.app.AppReplay,
    ) = Unit
}
