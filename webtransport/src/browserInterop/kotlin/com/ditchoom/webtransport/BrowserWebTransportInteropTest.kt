package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.fromHexString
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.tls.CertificateHash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

/**
 * **Browser** WebTransport conformance, driven through the *production* `browserMain` wrapper
 * ([connectWebTransport] → `openBrowserSession`, which wraps the platform `WebTransport` object)
 * in **real headless Chrome via Karma**. Unlike the JVM/Linux/Apple [WebTransportTestSuite], the browser
 * has no in-process QUIC server, so this dials an **externally-launched** `bindHttp3`
 * ([BrowserInteropServer]) presenting the `pinned` EC P-256 leaf, accepted via the W3C
 * `serverCertificateHashes` trust check (the only self-signed path a browser allows).
 *
 * The server's ephemeral port + leaf SHA-256 are injected at build time through the generated
 * [BrowserInteropConfig] (the orchestration script starts the server, then runs `jsBrowserTest`). When no
 * server was configured ([BrowserInteropConfig.URL] empty — e.g. a plain `jsBrowserTest`), every test
 * **skips** so this never fails a server-less run. The whole source set is opt-in behind
 * `-PwtBrowserInterop`, so default builds/CI never require Chrome.
 *
 * Tests return a `Promise` (the Kotlin/JS + Kotlin/Wasm async-test shape) so real WebTransport I/O runs
 * on the browser event loop. This source set compiles for **both** `jsTest` and `wasmJsTest` (added as a
 * shared `srcDir` under `-PwtBrowserInterop`), so the wasmJs reset → neutral-exception mapping is exercised
 * in Chrome too, not just compile-checked.
 */
@OptIn(com.ditchoom.io.ExperimentalIoApi::class)
class BrowserWebTransportInteropTest {
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))

    private suspend fun connectOnOwner(
        url: String,
        options: WebTransportOptions,
    ): WebTransportSession = 
        owner
            .connectWebTransport(BrowserWebTransport(), com.ditchoom.http.Url.Https(url), options)
            .getOrElse { fail("no session to $url: $it") }

    @Test
    fun bidiRoundTrip() =
        browserTest {
            val base = BrowserInteropConfig.URL
            if (base.isEmpty()) return@browserTest // no interop server configured → skip
            val session = connectOnOwner("${base}wt", pinnedOptions())
            try {
                assertEquals("echo:hello", session.roundTripBidi("hello"))
            } finally {
                session.close()
            }
        }

    @Test
    fun twoSessionsEachRoundTrip() =
        browserTest {
            val base = BrowserInteropConfig.URL
            if (base.isEmpty()) return@browserTest // no interop server configured → skip
            // Two sessions (the browser pools their HTTP/3 connection transparently); each round-trips
            // its own bidi stream — the browser analogue of the multiplexed Phase-4 DONE bar.
            val a = connectOnOwner("${base}a", pinnedOptions())
            val b = connectOnOwner("${base}b", pinnedOptions())
            try {
                assertEquals("echo:from-a", a.roundTripBidi("from-a"))
                assertEquals("echo:from-b", b.roundTripBidi("from-b"))
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun streamReset_surfacesNeutralExceptionWithCode() =
        browserTest {
            val base = BrowserInteropConfig.URL
            if (base.isEmpty()) return@browserTest // no interop server configured → skip
            // The `/reset` route makes the server abort both directions of the stream with 0x1e7 (kept in
            // sync with BrowserInteropServer.BROWSER_RESET_CODE). The browser must surface it as the SAME
            // neutral stream-abort exception the native backends raise (cross-backend parity).
            //
            // W3C WebTransport §7.4 errors the writable with a WebTransportError whose streamErrorCode is
            // the STOP_SENDING code, so a conforming browser raises WebTransportStreamException(0x1e7).
            // Chrome does not always: when the stream's data pipe closes before the STOP_SENDING
            // notification is dispatched (blink OutgoingStream::HandlePipeClosed), it errors the writable
            // with a code-less NetworkError and drops the notification — the WithoutCode variant.
            val session = connectOnOwner("${base}reset", pinnedOptions())
            try {
                withTimeout(5.seconds) {
                    val stream = session.openedStream()
                    stream.write("hello".toReadBuffer()).fold({ }, { fail("the first write failed: $it") })
                    // Writes go on until the peer's STOP_SENDING reaches the page: then the write answers the reset.
                    var end: End? = null
                    while (end == null) {
                        stream.write("x".toReadBuffer()).fold({ }, { end = it as End })
                        if (end == null) delay(25)
                    }
                    val reset = end as? End.PeerReset ?: fail("the write ended as $end, not as the peer's reset")
                    // Chrome may drop the code (a code-less NetworkError); a conforming browser carries it.
                    if (reset.code != EndCode.None) assertEquals(RawCode(0x1e7L), reset.code)
                    // The peer's RESET_STREAM ends the read side as a reset, never as a clean end.
                    val read = stream.read { }.fold({ fail("the read took bytes") }, { it })
                    assertTrue(read is End.PeerReset, "the read ended as $read")
                }
            } finally {
                session.close()
            }
        }

    private fun pinnedOptions(): WebTransportOptions =
        WebTransportOptions.Default.withServerCertificateHashes(listOf(CertificateHash.sha256(hexToBuffer(BrowserInteropConfig.CERT_SHA256_HEX)).getOrElse { fail("$it") }))
}

/**
 * Run [block] as a browser async test on the **real** event loop (not a virtual-time test dispatcher —
 * this drives actual WebTransport network I/O). [GlobalScope.promise]'s wasmJs builder constrains the
 * lambda result to `JsAny?` (js is unconstrained), so end on `null` once here — keeping each test body a
 * plain `suspend` block that may early-`return@browserTest` to skip when no interop server is configured.
 */
@OptIn(DelicateCoroutinesApi::class)
private fun browserTest(block: suspend () -> Unit) =
    GlobalScope.promise {
        block()
        null
    }

/**
 * Decode a hex string into a read-ready [PlatformBuffer] (the 32-byte sha-256 leaf hash).
 *
 * `fromHexString` allocates from the receiver and returns the buffer read-ready, which is the whole of
 * what this used to stage by hand (allocate → `toReadBuffer` the digits → `decodeHexInto` → reset). The
 * factory is `deterministic()` because it is native-backed on js and wasmJs alike, so this one source
 * set still compiles unchanged into both browser test binaries.
 */
private fun hexToBuffer(hex: String): PlatformBuffer = BufferFactory.deterministic().fromHexString(hex)

/** The bidirectional stream this session opened, or the test fails with why none was. */
private suspend fun WebTransportSession.openedStream(): WebTransportStream =
    when (val opened = open()) {
        is StreamOpen.Opened -> opened.stream
        is StreamNotOpened -> fail("no stream: $opened")
    }

/** Open a bidi stream, send [msg], half-close the send side, read the echoed reply to end-of-stream. */
private suspend fun WebTransportSession.roundTripBidi(msg: String): String {
    val stream = openedStream()
    stream.write(msg.toReadBuffer()).fold({ }, { fail("the write failed: $it") }) // String -> ReadBuffer directly (no ByteArray hop)
    stream.closeWrite().fold({ }, { fail("closeWrite failed: $it") })
    return withTimeout(5.seconds) {
        val all = StringBuilder()
        stream.readEach { all.append(readString()) }
        all.toString()
    }
}
