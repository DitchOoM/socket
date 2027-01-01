@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h1.server

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.Unsupported
import com.ditchoom.http.h1.H1ExchangeEnded
import com.ditchoom.http.h1.H1Outcome
import com.ditchoom.http.h1.H1Refused
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.H1Serving
import com.ditchoom.http.h1.server.Http1ServedRig.Companion.FIN
import com.ditchoom.http.h1.server.Http1ServedRig.Companion.get
import com.ditchoom.http.h1.server.Http1ServedRig.Companion.post
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** What a served HTTP/1.1 connection does with a client, over its link's own bytes and on virtual time. */
class Http1ServerTest {
    private suspend fun ServerExchange.content(): String {
        val text = StringBuilder()
        request.body.readEach { text.append(readString()) }
        return text.toString()
    }

    private suspend fun ServerExchange.say(text: String): Responded =
        respond(Status.Ok, Fields.Empty) { write { writeText(text) }.fold({}, { fail("$it") }) }

    private val ServerExchange.path: String get() = request.head.target.text

    private val empty = "HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n"

    private fun chunked(text: String) =
        "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n${text.length.toString(16)}\r\n$text\r\n0\r\n\r\n"

    private val closing = "HTTP/1.1 200 OK\r\ncontent-length: 0\r\nconnection: close\r\n\r\n$FIN"

    // ── one connection, its requests in order ────────────────────────────────────────────────────────────────────────

    @Test
    fun aConnectionCarriesOneRequestAfterAnother() {
        val rig = Http1ServedRig { say(path + content()) }
        assertEquals(chunked("/a"), rig.ask(get("/a")))
        assertEquals(chunked("/bxyz"), rig.ask(post("/b", "Content-Length: 3") + "xyz"))
        assertEquals(chunked("/cwiki"), rig.ask(post("/c", "Transfer-Encoding: chunked") + "2\r\nwi\r\n2\r\nki\r\n0\r\n\r\n"))
        assertEquals(chunked("/d"), rig.ask(get("/d")))
    }

    @Test
    fun aClientThatAsksForTheCloseHasIt() {
        assertEquals(closing, Http1ServedRig { respond(Status.Ok) }.ask(get("/", "Connection: close")))
    }

    @Test
    fun anHttp10ClientHasItsCloseOrItsKeepAlive() {
        assertEquals(closing.replace("HTTP/1.1", "HTTP/1.0"), Http1ServedRig { respond(Status.Ok) }.ask("GET / HTTP/1.0\r\n\r\n"))
        // Content of no known length ends with the connection: HTTP/1.0 has no chunks.
        assertEquals(
            "HTTP/1.0 200 OK\r\nconnection: close\r\n\r\nhi$FIN",
            Http1ServedRig { say("hi") }.ask("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"),
        )
        val kept = Http1ServedRig { respond(Status.Ok) }
        repeat(2) {
            assertEquals(
                "HTTP/1.0 200 OK\r\ncontent-length: 0\r\nconnection: keep-alive\r\n\r\n",
                kept.ask("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n"),
            )
        }
    }

    /** A handler of every version may build its head for another one: the wire has the connection's. */
    @Test
    fun aHeadOfAnotherVersionGoesOutAsThisOne() {
        assertEquals(empty, Http1ServedRig { respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) }.ask(get("/")))
    }

    @Test
    fun contentOfAKnownLengthSaysIt() {
        val rig = Http1ServedRig { respond(Status.Ok, text("hello")) }
        val head = "HTTP/1.1 200 OK\r\ncontent-length: 5\r\n\r\n"
        assertEquals(head + "hello", rig.ask(get("/")))
        assertEquals(head, rig.ask("HEAD / HTTP/1.1\r\nHost: h\r\n\r\n"))
    }

    @Test
    fun aStatusWithoutContentHasNone() {
        val rig = Http1ServedRig { if (path == "/204") respond(Status.NoContent) else respond(Status.NotModified) }
        assertEquals("HTTP/1.1 204 No Content\r\n\r\n", rig.ask(get("/204")))
        assertEquals("HTTP/1.1 304 Not Modified\r\n\r\n", rig.ask(get("/304")))
    }

    @Test
    fun trailersGoBothWays() {
        val rig =
            Http1ServedRig {
                content()
                val got = assertIs<Trailers.Received>(request.trailers()).fields
                respond(Status.Ok, Fields.Empty) {
                    closeWrite(got).fold({}, { fail("$it") })
                }
            }
        val heard = rig.ask(post("/", "Transfer-Encoding: chunked") + "1\r\nx\r\n0\r\nX-Sum: 9\r\n\r\n")
        assertEquals(
            "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n0\r\nx-sum: 9\r\n\r\n",
            heard.lowercase().replace("http/1.1 200 ok", "HTTP/1.1 200 OK"),
        )
    }

    /** Trailers have a place behind chunks only: any other answer says so, and goes on. */
    @Test
    fun trailersThatCannotGoAreRefusedAndTheAnswerGoesOn() {
        val told = ArrayList<Failure>()

        suspend fun ServerExchange.trailing(fields: Fields): Responded =
            respond(Status.Ok, fields) {
                write { writeText("ok") }.fold({}, { fail("$it") })
                closeWrite(fieldsOf("x-sum" to "9")).fold({}, { told += it })
            }
        assertEquals(
            "HTTP/1.0 200 OK\r\nconnection: close\r\n\r\nok$FIN",
            Http1ServedRig { trailing(Fields.Empty) }.ask("GET / HTTP/1.0\r\n\r\n"),
        )
        assertEquals(
            "HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok",
            Http1ServedRig { trailing(fieldsOf("content-length" to "2")) }.ask(get("/")),
        )
        assertIs<Unsupported>(told[0])
        assertIs<FieldNotAllowed>(told[1])
    }

    /** RFC 9112 section 3.2.2: a target that is a URL names the host, whatever Host says of itself. */
    @Test
    fun theAuthorityIsTheTargetsWhereItNamesOne() {
        val named = ArrayList<String>()
        val rig =
            Http1ServedRig {
                named += (request.authority as RequestAuthority.Named).authority.text
                respond(Status.Ok)
            }
        rig.say("GET http://a.test/x HTTP/1.0\r\nConnection: keep-alive\r\n\r\n")
        rig.say("GET /x HTTP/1.1\r\nHost: b.test:8080\r\n\r\n")
        rig.say("CONNECT c.test:443 HTTP/1.1\r\nHost: c.test:443\r\n\r\n")
        assertEquals(listOf("a.test", "b.test:8080", "c.test:443"), named)
    }

    // ── pipelining ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun pipelinedRequestsRunOneAtATimeInTheirOrder() {
        val gates = List(3) { CompletableDeferred<Unit>() }
        val began = ArrayList<String>()
        val rig =
            Http1ServedRig {
                began += path
                gates[began.size - 1].await()
                say(path)
            }
        rig.say(get("/0") + get("/1") + get("/2"))
        assertEquals(listOf("/0"), began, "a request waits for the handler of the one before it")
        gates[0].complete(Unit)
        assertEquals(chunked("/0"), rig.heard())
        assertEquals(listOf("/0", "/1"), began)
        gates[2].complete(Unit)
        gates[1].complete(Unit)
        assertEquals(chunked("/1") + chunked("/2"), rig.heard())
    }

    /** A handler that goes on after its answer still has the connection's turn: a client cannot leave handlers behind and get new ones. */
    @Test
    fun aHandlerThatGoesOnAfterItsAnswerHoldsTheNextOneBack() {
        val goesOn = CompletableDeferred<Unit>()
        var began = 0
        val rig =
            Http1ServedRig {
                began++
                respond(Status.Ok).also { goesOn.await() }
            }
        assertEquals(empty, rig.ask(get("/0")))
        assertEquals("", rig.ask(get("/1")))
        assertEquals(1, began)
        goesOn.complete(Unit)
        assertEquals(empty, rig.heard())
    }

    /** Past the bound nothing more is read: the client hears the close with the last answer and asks elsewhere for the rest. */
    @Test
    fun requestsPastTheBoundAreNotReadAndTheConnectionCloses() {
        val gate = CompletableDeferred<Unit>()
        var began = 0
        val rig =
            Http1ServedRig(H1ServerSettings.Default.withMaxInFlight(2)) {
                began++
                gate.await()
                respond(Status.Ok)
            }
        rig.say(get("/0") + get("/1") + get("/2"))
        rig.say(get("/3").repeat(1000))
        assertEquals(0L, rig.link.held, "nothing of what is past the bound is kept")
        gate.complete(Unit)
        assertEquals(empty + closing, rig.heard())
        assertEquals(2, began)
    }

    /** A request behind an answer that closes the connection is not run: its client sends it again. */
    @Test
    fun aRequestBehindTheCloseIsNotRun() {
        var began = 0
        val rig =
            Http1ServedRig {
                began++
                respond(ResponseHead(Status.Ok, HttpVersion.Http11, fieldsOf("connection" to "close")))
            }
        rig.say(get("/0") + get("/1"))
        assertEquals("HTTP/1.1 200 OK\r\nconnection: close\r\ncontent-length: 0\r\n\r\n$FIN", rig.heard())
        assertEquals(1, began)
        rig.link.finish()
        assertTrue(rig.served.isCompleted)
    }

    // ── Expect: 100-continue ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theContentIsInvitedWhenTheHandlerReadsIt() {
        val reads = CompletableDeferred<Unit>()
        val rig =
            Http1ServedRig {
                reads.await()
                say(content())
            }
        assertEquals("", rig.ask(post("/", "Expect: 100-continue", "Content-Length: 2")))
        // The client waits to be asked: that is no slowness of its own.
        rig.pass(120.seconds)
        assertEquals("", rig.heard())
        reads.complete(Unit)
        assertEquals("HTTP/1.1 100 Continue\r\n\r\n", rig.heard())
        assertEquals(chunked("hi"), rig.ask("hi"))
        assertEquals("", rig.ask(post("/", "Expect: 100-continue", "Content-Length: 2")).substringAfter("100 Continue\r\n\r\n"))
    }

    @Test
    fun anAnswerThatNeedsNoContentDoesNotInviteItAndCloses() {
        val rig = Http1ServedRig { respond(Status.Unauthorized) }
        assertEquals(
            "HTTP/1.1 401 Unauthorized\r\ncontent-length: 0\r\nconnection: close\r\n\r\n$FIN",
            rig.ask(post("/", "Expect: 100-continue", "Content-Length: 2")),
        )
    }

    @Test
    fun anUnknownExpectationIsRefusedAndItsHandlerNotRun() {
        val rig = Http1ServedRig { fail("run") }
        assertEquals("HTTP/1.1 417 Expectation Failed\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/", "Expect: tea")))
    }

    // ── a stranger's slowness ────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aSlowHeadIsAnswered408() {
        val rig = Http1ServedRig { fail("run") }
        rig.say("GET / HTTP/1.1\r\n")
        repeat(29) {
            rig.pass(1.seconds)
            assertEquals("", rig.ask("X-$it: a\r\n"), "after $it s")
        }
        rig.pass(1.seconds)
        assertEquals("HTTP/1.1 408 Request Timeout\r\ncontent-length: 0\r\nconnection: close\r\n\r\n$FIN", rig.heard())
        assertTrue(rig.facts().any { it is H1Refused })
    }

    @Test
    fun aHeadOverItsBoundIsRefusedBeforeItIsWhole() {
        val rig = Http1ServedRig { fail("run") }
        rig.say("GET / HTTP/1.1\r\n")
        var heard = ""
        for (i in 0 until 100) {
            heard += rig.ask("X-$i: ${"a".repeat(1000)}\r\n")
            if (heard.isNotEmpty()) break
        }
        assertEquals("HTTP/1.1 431 Request Header Fields Too Large\r\ncontent-length: 0\r\nconnection: close\r\n\r\n$FIN", heard)
        rig.say("a".repeat(100_000))
        assertEquals(0L, rig.link.held)
    }

    @Test
    fun aConnectionWithNothingToDoIsEnded() {
        val answers = CompletableDeferred<Unit>()
        val rig =
            Http1ServedRig {
                answers.await()
                respond(Status.Ok)
            }
        rig.pass(50.seconds)
        assertEquals("", rig.ask(get("/")))
        rig.pass(100.seconds)
        assertEquals("", rig.heard(), "a request that is still answered keeps the connection")
        answers.complete(Unit)
        assertEquals(empty, rig.heard())
        rig.pass(119.seconds)
        assertEquals("", rig.heard())
        rig.pass(2.seconds)
        assertEquals(FIN, rig.heard())
        assertFalse(rig.served.isCompleted, "the client's own end is waited for")
        rig.pass(121.seconds)
        assertTrue(rig.served.isCompleted, "but not for ever")
    }

    @Test
    fun contentThatStopsIsAnswered408AndItsHandlerHearsIt() {
        val ends = CompletableDeferred<End>()
        val rig =
            Http1ServedRig(waits = ServerWaits.Default.withIdle(Deadline.UntilClosed)) {
                ends.complete(request.body.readEach { skip() })
                respond(Status.Ok)
            }
        rig.say(post("/", "Content-Length: 10") + "abc")
        rig.pass(59.seconds)
        assertEquals("", rig.heard())
        rig.pass(2.seconds)
        assertEquals("HTTP/1.1 408 Request Timeout\r\ncontent-length: 0\r\nconnection: close\r\n\r\n$FIN", rig.heard())
        assertIs<End.Lost>(ends.now())
    }

    /** A byte that arrives begins the wait for content anew; one that does not come ends it. */
    @Test
    fun aReadOfTheContentHasItsBound() {
        val rig =
            Http1ServedRig {
                val end = request.body.readEach { skip() }
                if (end is End.Lost) respond(Status.RequestTimeout) else respond(Status.Ok)
            }
        rig.say(post("/", "Content-Length: 10"))
        rig.pass(59.seconds)
        rig.say("a")
        rig.pass(59.seconds)
        assertEquals("", rig.heard())
        rig.pass(2.seconds)
        assertTrue(rig.heard().startsWith("HTTP/1.1 408 "))
    }

    // ── content the handler left ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aLittleContentLeftIsReadAndTheConnectionGoesOn() {
        val rig = Http1ServedRig { respond(Status.Ok) }
        val half = "a".repeat(H1Serving.LEFT_BYTES.toInt() / 2)
        assertEquals(empty, rig.ask(post("/", "Content-Length: ${H1Serving.LEFT_BYTES}") + half))
        assertEquals("", rig.ask(half))
        assertEquals(empty, rig.ask(post("/", "Transfer-Encoding: chunked")))
        assertEquals(empty, rig.ask("3\r\nabc\r\n0\r\nX-Late: 1\r\n\r\n" + get("/")))
        assertEquals(0, rig.link.keptOutstanding)
    }

    @Test
    fun moreContentThanThatIsNotRead() {
        val rig = Http1ServedRig { respond(Status.Ok) }
        assertEquals(empty + FIN, rig.ask(post("/", "Content-Length: ${H1Serving.LEFT_BYTES + 1}")))
        rig.say("a".repeat(100_000))
        assertEquals(0L, rig.link.held)
    }

    @Test
    fun contentWithoutAnEndIsReadToTheBound() {
        val rig = Http1ServedRig { respond(Status.Ok) }
        assertEquals(empty, rig.ask(post("/", "Transfer-Encoding: chunked")))
        val chunk = "1000\r\n" + "a".repeat(4096) + "\r\n"
        var sent = 0L
        while (rig.ask(chunk) == "") {
            sent += chunk.length
            check(sent < 4 * H1Serving.LEFT_BYTES) { "reads on for ever" }
        }
        assertTrue(sent >= H1Serving.LEFT_BYTES - chunk.length, "$sent")
    }

    @Test
    fun contentThatTricklesIsReadForItsTime() {
        val rig = Http1ServedRig { respond(Status.Ok) }
        assertEquals(empty, rig.ask(post("/", "Content-Length: 100")))
        repeat(29) {
            rig.pass(1.seconds)
            assertEquals("", rig.ask("a"), "after $it s")
        }
        rig.pass(2.seconds)
        assertEquals(FIN, rig.heard())
    }

    /** A long time passes between the head and the handler's return: what it left still has its whole time. */
    @Test
    fun theTimeForWhatIsLeftBeginsWhenTheHandlerReturns() {
        val answers = CompletableDeferred<Unit>()
        val rig =
            Http1ServedRig {
                answers.await()
                respond(Status.Ok)
            }
        rig.say(post("/", "Content-Length: 4") + "ab")
        rig.pass(45.seconds)
        answers.complete(Unit)
        assertEquals(empty, rig.heard())
        assertEquals(empty, rig.ask("cd" + get("/")))
    }

    // ── smuggling and splitting ──────────────────────────────────────────────────────────────────────────────────────

    /** Every way two readers could disagree where a request ends: refused, and what stands behind it is never a request. */
    @Test
    fun whatCouldBeReadTwoWaysIsRefusedAndNothingBehindItIsRun() {
        val rows =
            listOf(
                "Content-Length: 5\r\nTransfer-Encoding: chunked" to "0\r\n\r\n",
                "Content-Length: 5\r\nContent-Length: 6" to "hello",
                "Content-Length: +5" to "hello",
                "Content-Length: 5, 6" to "hello",
                "Transfer-Encoding: chunked, chunked" to "0\r\n\r\n",
                "Transfer-Encoding: xchunked" to "0\r\n\r\n",
                "Transfer-Encoding: chunked\r\nTransfer-Encoding: identity" to "0\r\n\r\n",
                "Transfer-Encoding : chunked" to "0\r\n\r\n",
                "X: a\r\n Transfer-Encoding: chunked" to "0\r\n\r\n",
                "X: a\nContent-Length: 5" to "hello",
            )
        for ((fields, content) in rows) {
            val run = ArrayList<String>()
            val rig =
                Http1ServedRig {
                    run += path
                    content()
                    respond(Status.Ok)
                }
            val heard = rig.ask("POST /first HTTP/1.1\r\nHost: h\r\n$fields\r\n\r\n$content" + get("/smuggled"))
            assertTrue(heard.startsWith("HTTP/1.1 400 ") || heard.startsWith("HTTP/1.1 501 "), "$fields: $heard")
            assertTrue(heard.endsWith("connection: close\r\n\r\n$FIN"), "$fields: $heard")
            assertEquals(emptyList(), run, fields)
        }
    }

    @Test
    fun aBadChunkEndsItsRequestAndNothingBehindItIsRun() {
        for (chunk in listOf(
            "5;\nhello\r\n",
            "0x5\r\nhello\r\n",
            "-1\r\nhello\r\n",
            "5\r\nhelloX\r\n",
            "FFFFFFFFFFFFFFFFF\r\n",
            "\r\nhello\r\n",
            "5 \nhello\r\n",
        )) {
            val run = ArrayList<String>()
            var whole = false
            val rig =
                Http1ServedRig {
                    run += path
                    whole = request.body.readEach { skip() } == End.PeerFinished
                    respond(Status.Ok)
                }
            val heard = rig.ask(post("/first", "Transfer-Encoding: chunked") + chunk + "0\r\n\r\n" + get("/smuggled"))
            assertEquals("HTTP/1.1 400 Bad Request\r\ncontent-length: 0\r\nconnection: close\r\n\r\n$FIN", heard, chunk)
            assertEquals(listOf("/first"), run, chunk)
            assertFalse(whole, chunk)
        }
    }

    /** Fields that were not made by a [FieldList], which checks them: any implementation of the interface comes this far. */
    private class Unchecked(
        private val field: String,
        private val text: String,
    ) : Fields {
        override val size: Int get() = 1

        override fun name(index: Int): FieldName = FieldName(field)

        override fun value(index: Int): ReadBuffer = text(text)
    }

    @Test
    fun aFieldThatWouldSplitTheAnswerIsNotSent() {
        for (value in listOf("a\r\nSet-Cookie: b", "a\nb", "a\rb", "a\u0000b")) {
            val told = CompletableDeferred<Responded>()
            val rig =
                Http1ServedRig {
                    respond(
                        ResponseHead(Status.Ok, HttpVersion.Http11, Unchecked("x-from-user", value)),
                    ).also { told.complete(it) }
                }
            assertEquals("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/")))
            assertIs<FieldNotAllowed>(assertIs<Responded.NotSent>(told.now()).why)
        }
    }

    /** Nobody takes what the handler writes under a head that was refused: its write says so, and does not wait for room that never comes. */
    @Test
    fun aHandlerThatWritesUnderARefusedHeadHearsIt() {
        val told = CompletableDeferred<Failure>()
        val rig =
            Http1ServedRig {
                respond(ResponseHead(Status.Ok, HttpVersion.Http11, Unchecked("x-from-user", "a\r\nb"))) {
                    repeat(1024) { write { writeText("x".repeat(1024)) }.fold({}, { why -> told.complete(why) }) }
                }
            }
        assertEquals("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/")))
        assertIs<End.WeReset>(told.now())
    }

    @Test
    fun aLengthOnAStatusWithoutContentIsRefusedByItsName() {
        val told = CompletableDeferred<Responded>()
        val rig =
            Http1ServedRig {
                respond(ResponseHead(Status.NoContent, HttpVersion.Http11, Unchecked("content-length", "5"))).also { told.complete(it) }
            }
        assertEquals("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/")))
        val why = assertIs<Responded.NotSent>(told.now()).why
        assertEquals("content-length", assertIs<FieldNotAllowed>(why).name.text.lowercase())
    }

    @Test
    fun aTrailerThatWouldSplitTheAnswerIsNotSent() {
        for ((name, value) in listOf("x-a" to "a\r\n\r\nHTTP/1.1 200 OK", "content-length" to "7", "transfer-encoding" to "chunked")) {
            val told = CompletableDeferred<Outcome<Unit, Failure>>()
            val rig = Http1ServedRig { respond(Status.Ok, Fields.Empty) { told.complete(closeWrite(Unchecked(name, value))) } }
            assertEquals("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n0\r\n\r\n", rig.ask(get("/")))
            told.now().fold({ fail(name) }, { assertIs<FieldNotAllowed>(it) })
        }
    }

    // ── a handler that fails ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aHandlerThatThrewIsA500AndTheConnectionGoesOn() {
        val thrown = IllegalStateException("handler failed")
        val rig = Http1ServedRig { if (path == "/boom") throw thrown else respond(Status.Ok) }
        assertEquals("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/boom")))
        assertEquals(empty, rig.ask(get("/")))
        assertSame(thrown, rig.thrown())
    }

    @Test
    fun aHandlerThatWasCancelledIsA500Too() {
        val rig = Http1ServedRig { throw CancellationException("cancelled") }
        assertEquals("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/")))
    }

    /** No byte that could pass for the end of the answer: the client sees the cut. */
    @Test
    fun aHandlerThatThrewAfterItsHeadHasItsConnectionCut() {
        val thrown = IllegalStateException("handler failed")
        val rig =
            Http1ServedRig {
                respond(Status.Ok, Fields.Empty) {
                    write { writeText("part") }.fold({}, { fail("$it") })
                    throw thrown
                }
            }
        assertEquals("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n4\r\npart", rig.ask(get("/")))
        assertTrue(rig.link.isEnded)
        assertSame(thrown, rig.thrown())
        assertSame(thrown, assertIs<End.Threw>(rig.served.now().fold({ it.end }, { it })).cause)
    }

    @Test
    fun contentThatIsNotOfTheDeclaredLengthCutsTheConnection() {
        for (written in listOf("a", "abc")) {
            val told = CompletableDeferred<Responded>()
            val rig =
                Http1ServedRig {
                    respond(
                        Status.Ok,
                        fieldsOf("content-length" to "2"),
                    ) { write { writeText(written) }.let { } }.also { told.complete(it) }
                }
            val heard = rig.ask(get("/"))
            assertFalse("abc" in heard, "nothing over the length: $heard")
            assertTrue(rig.link.isEnded, written)
            assertFalse(told.now() is Responded.Sent, "${told.now()}")
        }
    }

    private fun Http1ServedRig.thrown(): Throwable =
        facts()
            .filterIsInstance<H1ExchangeEnded>()
            .map { ((it.outcome as H1Outcome.Cut).end as End.Threw).cause }
            .single()

    // ── the owner's end ──────────────────────────────────────────────────────────────────────────────────────────────

    private fun Http1ServedRig.shutdown(how: Shutdown) = CoroutineScope(Dispatchers.Unconfined).launch { owner.shutdown(how).let { } }

    @Test
    fun aDrainEndsAnIdleConnectionAtOnce() {
        val rig = Http1ServedRig { respond(Status.Ok) }
        assertEquals(empty, rig.ask(get("/")))
        rig.shutdown(Shutdown.Graceful())
        assertEquals(FIN, rig.heard())
        rig.link.finish()
        assertEquals(0, rig.served.now().fold({ it.cut }, { fail("$it") }))
    }

    @Test
    fun aDrainLetsWhatWasReadFinishAndSaysTheClose() {
        val gate = CompletableDeferred<Unit>()
        val rig =
            Http1ServedRig {
                gate.await()
                respond(Status.Ok)
            }
        rig.say(get("/0") + get("/1"))
        rig.shutdown(Shutdown.Graceful(300.seconds))
        assertEquals("", rig.ask(get("/late")))
        gate.complete(Unit)
        assertEquals(empty + closing, rig.heard())
    }

    /** The answer is given while the request's content still arrives: it says the close all the same. */
    @Test
    fun aDrainSaysTheCloseWhileContentStillArrives() {
        val rig = Http1ServedRig { say(content()) }
        rig.say(post("/", "Content-Length: 4") + "ab")
        rig.shutdown(Shutdown.Graceful(300.seconds))
        assertTrue("connection: close" in rig.ask("cd"))
        val early = CompletableDeferred<Unit>()
        val streaming =
            Http1ServedRig {
                early.await()
                respond(Status.Ok, Fields.Empty) { write { writeText(content()) }.let { } }
            }
        streaming.say(post("/", "Content-Length: 4") + "ab")
        streaming.shutdown(Shutdown.Graceful(300.seconds))
        early.complete(Unit)
        assertTrue("connection: close" in streaming.heard())
        assertTrue(streaming.ask("cd").endsWith("0\r\n\r\n$FIN"))
    }

    @Test
    fun anAbortCuts() {
        val rig = Http1ServedRig { awaitCancellation() }
        rig.say(get("/0") + get("/1"))
        rig.shutdown(Shutdown.Immediate)
        assertEquals("", rig.heard())
        assertTrue(rig.link.isEnded)
        assertEquals(2, rig.served.now().fold({ it.cut }, { fail("$it") }))
    }

    @Test
    fun aClientThatLeavesEndsItsHandler() {
        val told = CompletableDeferred<Outcome<Unit, Failure>>()
        val goesOn = CompletableDeferred<Unit>()
        val rig =
            Http1ServedRig {
                respond(Status.Ok, Fields.Empty) {
                    goesOn.await()
                    told.complete(write { writeText("nobody reads this") })
                }
            }
        rig.say(get("/"))
        rig.link.end(End.PeerReset(com.ditchoom.outcome.EndCode.None))
        assertTrue(rig.served.isCompleted)
        assertEquals(1, rig.served.now().fold({ it.cut }, { fail("$it") }))
    }

    /** Heads, trailers and pieces: of a request that was answered, of one whose content was left, and of one whose handler never began. */
    @Test
    fun whatAConnectionHeldGoesBack() {
        val rig =
            Http1ServedRig {
                if (path == "/last") awaitCancellation()
                respond(Status.Ok)
            }
        rig.say(get("/"))
        rig.say(post("/left", "Transfer-Encoding: chunked"))
        rig.say("3\r\nabc\r\n0\r\nX-Late: 1\r\n\r\n")
        assertEquals(0, rig.memory.outstanding, "between requests nothing is held")
        rig.say(get("/last") + get("/queued"))
        assertTrue(rig.memory.outstanding > 0)
        rig.shutdown(Shutdown.Immediate)
        assertTrue(rig.served.isCompleted)
        assertEquals(0, rig.memory.outstanding)
        assertEquals(0, rig.memory.doubleFrees)
    }

    // ── the hand-over ────────────────────────────────────────────────────────────────────────────────────────────────

    private class Echo : Machine {
        private var owed = ""

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            owed += input.bytes.readText(input.bytes.remaining())
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            out.buffer().writeText(owed)
            owed = ""
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    @Test
    fun anUpgradedConnectionIsItsNewMachines() {
        val told = CompletableDeferred<Responded>()
        val rig =
            Http1ServedRig {
                val head = ResponseHead(Status(101), HttpVersion.Http11, fieldsOf("upgrade" to "echo", "connection" to "upgrade"))
                (this as Http1ServerExchange).switchTo(head, Echo()).also { told.complete(it) }
            }
        val heard = rig.ask(get("/", "Upgrade: echo", "Connection: upgrade") + "early")
        assertEquals("HTTP/1.1 101 Switching Protocols\r\nupgrade: echo\r\nconnection: upgrade\r\n\r\nearly", heard)
        assertEquals("later", rig.ask("later"))
        assertIs<Responded.Sent>(told.now())
        rig.pass(300.seconds)
        assertFalse(rig.link.isEnded, "no wait of HTTP's holds for what follows it")
    }

    @Test
    fun aRequestThatCannotSwitchDoesNot() {
        val told = CompletableDeferred<Responded>()
        val rig = Http1ServedRig { respond(Status(101)).also { told.complete(it) } }
        assertEquals("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n", rig.ask(get("/")))
        assertIs<Responded.NotSent>(told.now())
    }

    private fun <T> CompletableDeferred<T>.now(): T {
        assertTrue(isCompleted, "not told yet")
        var value: Any? = null
        CoroutineScope(Dispatchers.Unconfined).launch { value = await() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }
}
