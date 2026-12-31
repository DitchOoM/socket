@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.fromHexString
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Url
import com.ditchoom.io.Arrival
import com.ditchoom.io.ByteIn
import com.ditchoom.io.SendStream
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.webtransport.interop.InteropAsk
import com.ditchoom.webtransport.interop.heard
import com.ditchoom.webtransport.interop.heardWhole
import com.ditchoom.webtransport.interop.writePattern
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Our browser client ([connectWebTransport] with [BrowserWebTransport]) in a real Chrome or Safari against our own HTTP/3 server
 * (`BrowserInteropServerMain` of `:http3`), which `scripts/browser-interop.sh` starts first. The server's port and the hash of the certificate it
 * minted are compiled in ([BrowserInteropConfig]). The browser takes that certificate for its hash alone: no flag tells it to ignore certificates.
 * Where two browsers differ on purpose, [InteropBrowser] says what each does.
 *
 * What the server does with a session is what its path asks: [InteropAsk]. The same tests run as JS and as Wasm.
 */
class BrowserWebTransportInteropTest {
    /** The script reads the line to know that the run was in the browser it asked for. */
    @Test
    fun theBrowserHasWebTransport() {
        println("the browser is ${InteropBrowser.ofThisPage()}: ${pageUserAgent()}")
        println("the page: ${pageFacts()}")
        assertTrue(pageIsSecure(), "the page is no secure context, and only there has it WebTransport")
        assertTrue(pageHasWebTransport(), "this browser has no WebTransport: ${pageUserAgent()}")
    }

    @Test
    fun aBidirectionalStreamEchoes() =
        inThePage {
            session(InteropAsk.Echo) { assertEquals("echo:hello", echoed("hello")) }
        }

    /** The side that reads last closes: then every byte is the page's. */
    @Test
    fun everyByteTheServerFinishedIsThePagesWhenThePageCloses() =
        inThePage {
            for (size in SIZES) session(InteropAsk.Give(size)) { assertEquals(heardWhole(size), onTheFirstUni { heard() }) }
        }

    /**
     * The server's close waits until this machine has acknowledged every byte (`close-after-ack.py` reads that in Chrome's net log), but Chrome drops
     * what its page has not read by then. So the page has all of it or a front of it, and a front never ends as a finished stream.
     */
    @Test
    fun aServerThatClosesFirstMayCutWhatThePageHasNotRead() =
        inThePage {
            for (size in SIZES) {
                session(InteropAsk.GiveAndClose(size)) {
                    val got = onTheFirstUniOrTheEnd { heard() }
                    println("of $size bytes before the server's close the page has: $got")
                    if (got !=
                        heardWhole(size)
                    ) {
                        assertTrue(got.endsWith("$CLOSED_WITH_CODE_AND_REASON") && "End/ByPeer/PeerFinished" !in got, got)
                    }
                    if ("wrong" in got) assertTrue(", 0 wrong, " in got, got)
                    assertEquals("$CLOSED_WITH_CODE_AND_REASON", "${awaitEnd()}")
                }
            }
        }

    @Test
    fun twoSessionsEchoEachItsOwn() =
        inThePage {
            session(InteropAsk.Echo) {
                val outer = this
                session(InteropAsk.Echo) {
                    assertEquals("echo:from-b", echoed("from-b"))
                    assertEquals("echo:from-a", outer.echoed("from-a"))
                }
            }
        }

    @Test
    fun aUnidirectionalStreamGoesEachWay() =
        inThePage {
            session(InteropAsk.Echo) {
                openedUni().say("one way")
                assertEquals("echo:one way", onTheFirstUni { text() })
            }
        }

    /** A datagram may be lost, so one is sent until an echo came. */
    @Test
    fun aDatagramEchoes() =
        inThePage {
            session(InteropAsk.Echo) {
                var sent = 0
                while (true) {
                    datagrams.send("datagram ${sent++}".toReadBuffer()).let { }
                    when (val came = withTimeoutOrNull(500.milliseconds) { datagrams.receive { it.payload.readString() } }) {
                        null -> continue
                        is DatagramReceipt.Received -> {
                            assertTrue(came.value in (0 until sent).map { "datagram $it" }, came.value)
                            break
                        }
                        is DatagramReceipt.Closed -> fail("the datagrams ended after $sent sent: $came")
                    }
                }
            }
        }

    /** The page is told no more than that the connect failed; the server that refused it is there, as the right hash shows at once. */
    @Test
    fun aWrongHashIsRefused() =
        inThePage {
            val hash = BrowserInteropConfig.CERT_SHA256_HEX
            val wrong = (if (hash.first() == '0') "1" else "0") + hash.drop(1)
            assertIs<WebTransportFailure.PlatformFailed>(refused(InteropAsk.Echo, pinned(wrong)))
            session(InteropAsk.Echo) { assertEquals("echo:right", echoed("right")) }
        }

    @Test
    fun aCertificateNoHashNamesIsRefused() =
        inThePage {
            assertIs<WebTransportFailure.PlatformFailed>(refused(InteropAsk.Echo, WebTransportOptions.Default))
        }

    @Test
    fun aSessionTheServerRefusesIsAFailure() =
        inThePage {
            assertIs<WebTransportFailure.PlatformFailed>(refused(InteropAsk.Refuse, pinned()))
        }

    /**
     * W3C WebTransport errors the readable with the code of the server's RESET_STREAM and the writable with that of its STOP_SENDING.
     * [InteropBrowser.toldOf] is what this browser may make of it.
     */
    @Test
    fun aStreamTheServerResetsEndsAsAReset() =
        inThePage {
            session(InteropAsk.Reset) {
                val stream = opened()
                stream.write { writeText("hello") }.fold({ }, { fail("the first write failed: $it") })
                val read = assertIs<End.PeerReset>(stream.readEach { skip() })
                assertResetCode(read.code)
                val write = CompletableDeferred<Failure>()
                while (!write.isCompleted) stream.write { writeText("x") }.fold({ }, { write.complete(it) })
                assertResetCode(assertIs<End.PeerReset>(write.await()).code)
            }
        }

    /**
     * A reset overtakes what the stream still has to deliver, the header that names its session too, and then no session hears of the stream (the
     * draft's section 4.4). So the page resets once the server reads it. How much of the write the server has is not certain, only the end is.
     */
    @Test
    fun theServerIsToldTheCodeOfThePagesReset() =
        inThePage {
            for (code in CODES) {
                val name = newName()
                session(InteropAsk.TakeOne(name)) {
                    val stream = openedUni()
                    stream.writePattern(8)
                    assertEquals(InteropAsk.READING, onTheFirstUni { text() })
                    stream.reset(code)
                    assertToldReset(code, told(name))
                }
            }
        }

    @Test
    fun theServerIsToldTheCodeOfThePagesStop() =
        inThePage {
            for (code in CODES) {
                val name = newName()
                session(InteropAsk.Pour(name)) {
                    onTheFirstUni { stop(code) }
                    assertToldReset(code, told(name))
                }
            }
        }

    /** [InteropBrowser.sentFor] is what this browser may send for the page's code. */
    private fun assertToldReset(
        code: WebTransportAppErrorCode,
        told: String,
    ) {
        println("the page's ${code.end} is the server's $told")
        val mayBe = InteropBrowser.ofThisPage().sentFor(code)
        assertTrue(mayBe.any { told.endsWith("${End.PeerReset(it.end)}") }, "of ${code.end}: $told")
    }

    @Test
    fun everyByteThePageFinishedArrivesBeforeItsClose() =
        thePageWritesFinishesAndEnds(CLOSED_WITH_CODE_AND_REASON) { close(CLOSE_CODE, InteropAsk.CLOSE_REASON).let { } }

    @Test
    fun everyByteThePageFinishedArrivesBeforeItsBlockEnds() =
        thePageWritesFinishesAndEnds(End.PeerClosed(WebTransportAppErrorCode.None.end, PeerReason.of(""))) { }

    /** The way that loses nothing in any browser: the page closes once the server says that it has everything. */
    @Test
    fun everyByteThePageFinishedArrivesWhenThePageWaitsForTheServersAnswer() =
        inThePage {
            for (size in SIZES) {
                val name = newName()
                session(InteropAsk.TakeOne(name)) {
                    val stream = openedUni()
                    stream.writePattern(size)
                    stream.closeWrite().fold({ }, { fail("the finish of $size bytes failed: $it") })
                    assertEquals(heardWhole(size), told(name))
                }
            }
        }

    /** [last] is the last thing the session's block does, with the finish still under way: nobody waited for the page to say that the server has it. */
    private fun thePageWritesFinishesAndEnds(
        heard: End,
        last: suspend WebTransportSession.() -> Unit,
    ) = inThePage {
        for (size in SIZES) {
            val name = newName()
            coroutineScope {
                session(InteropAsk.Take(name)) {
                    val stream = openedUni()
                    stream.writePattern(size)
                    launch(
                        start = CoroutineStart.UNDISPATCHED,
                    ) { stream.closeWrite().fold({ }, { fail("the finish of $size bytes failed: $it") }) }
                    last()
                }
            }
            assertHeardBeforeTheClose(size, heard, told(name))
        }
    }

    /** [InteropBrowser.finishAtClose] is what this browser does with a finish that its page's close follows at once. */
    private fun assertHeardBeforeTheClose(
        size: Int,
        end: End,
        told: String,
    ) {
        println("of $size bytes the page finished before its close the server has: $told")
        when (InteropBrowser.ofThisPage().finishAtClose) {
            FinishAtClose.Arrives -> assertEquals("${heardWhole(size)}\n$end", told)
            FinishAtClose.MayBeCut -> {
                // Whole, a front of it that never ends as a finished stream, or nothing; the session's own end is certain.
                val lines = told.lines()
                assertEquals("$end", lines.last(), told)
                assertTrue(lines.size <= 2, told)
                val stream = if (lines.size == 2) lines.first() else return
                if (stream != heardWhole(size)) assertTrue(", 0 wrong, " in stream && "${End.PeerFinished}" !in stream, told)
            }
        }
    }

    /** [block] in a session that asks for [ask]. */
    private suspend fun <R> session(
        ask: InteropAsk,
        block: suspend WebTransportSession.() -> R,
    ): R = connectWebTransport(BrowserWebTransport(), urlOf(ask), pinned()) { block() }.getOrElse { fail("no session to ${ask.path}: $it") }

    private suspend fun refused(
        ask: InteropAsk,
        options: WebTransportOptions,
    ): WebTransportFailure {
        val why = connectWebTransport(BrowserWebTransport(), urlOf(ask), options) { }.fold({ fail("a session was made") }, { it })
        return assertIs<WebTransportRejected>(why).failure.also { println("refused ${ask.path}: ${it.describe()}") }
    }

    private fun urlOf(ask: InteropAsk) = Url.Https(BrowserInteropConfig.URL + ask.path)

    /** Accepts the server's certificate for its hash and for nothing else. */
    private fun pinned(hex: String = BrowserInteropConfig.CERT_SHA256_HEX): WebTransportOptions {
        val hash = CertificateHash.sha256(BufferFactory.deterministic().fromHexString(hex)).getOrElse { fail("$it") }
        return WebTransportOptions.Default.withServerCertificateHashes(listOf(hash))
    }

    /** Names what the server keeps; the server outlives the JS run and serves the Wasm one too. */
    private fun newName() = "${Random.nextLong().toULong()}"

    /** What the server kept under [name]. */
    private suspend fun told(name: String): String = session(InteropAsk.Told(name)) { onTheFirstUni { text() } }

    private fun assertResetCode(code: EndCode) {
        val browser = InteropBrowser.ofThisPage()
        assertTrue(code in browser.toldOf(WebTransportAppErrorCode(InteropAsk.RESET_CODE)), "$browser told the page $code")
    }

    private companion object {
        /** One packet, more than one flight, and more than a stream's first window. */
        val SIZES = listOf(8, 20_000, 1_000_000)
        val CODES = listOf(WebTransportAppErrorCode(7u), WebTransportAppErrorCode(InteropAsk.CLOSE_CODE))
        val CLOSE_CODE = WebTransportAppErrorCode(InteropAsk.CLOSE_CODE)
        val CLOSED_WITH_CODE_AND_REASON = End.PeerClosed(CLOSE_CODE.end, PeerReason.of(InteropAsk.CLOSE_REASON))
    }
}

/** Runs [block] on the page's own event loop, as real I/O needs, within less than Mocha's limit, so that a hang names its test. */
@OptIn(DelicateCoroutinesApi::class)
private fun inThePage(block: suspend () -> Unit) =
    GlobalScope.promise {
        withTimeout(25.seconds) { block() }
        null
    }

private suspend fun WebTransportSession.opened(): WebTransportStream =
    when (val opened = open()) {
        is StreamOpen.Opened -> opened.stream
        is StreamNotOpened -> fail("no stream: $opened")
    }

private suspend fun WebTransportSession.openedUni(): WebTransportSendStream =
    when (val opened = openUni()) {
        is StreamOpen.Opened -> opened.stream
        is StreamNotOpened -> fail("no stream: $opened")
    }

/** Sends [text] on a stream of its own and answers what comes back on it. */
private suspend fun WebTransportSession.echoed(text: String): String {
    val stream = opened()
    stream.say(text)
    return stream.text()
}

/** What [read] makes of the first unidirectional stream the server opens. */
private suspend fun <R> WebTransportSession.onTheFirstUni(read: suspend WebTransportReceiveStream.() -> R): R =
    firstUni(read, none = { fail("the session ended before a stream came: $it") })

/** [onTheFirstUni], or how the session ended before a stream came. */
private suspend fun WebTransportSession.onTheFirstUniOrTheEnd(read: suspend WebTransportReceiveStream.() -> String): String =
    firstUni(read, none = { "$it" })

private suspend fun <R> WebTransportSession.firstUni(
    read: suspend WebTransportReceiveStream.() -> R,
    none: (End) -> R,
): R =
    coroutineScope {
        val got = CompletableDeferred<R>()
        val accepting =
            launch {
                val end = acceptUniEach { got.complete(assertIs<Arrival.Confirmed<WebTransportReceiveStream>>(it).stream.read()) }
                if (!got.isCompleted) got.complete(none(end))
            }
        got.await().also { accepting.cancel() }
    }

/** Writes [text] and finishes. */
private suspend fun SendStream.say(text: String) {
    write { writeText(text) }.fold({ }, { fail("the write failed: $it") })
    closeWrite().fold({ }, { fail("the finish failed: $it") })
}

/** Everything to the server's finish, as text. */
private suspend fun ByteIn.text(): String {
    val all = StringBuilder()
    val end = readEach { all.append(readString()) }
    assertEquals<End>(End.PeerFinished, end, "after \"$all\"")
    return all.toString()
}
