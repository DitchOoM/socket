@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class, ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.WireCode
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The browser stream wrappers' mapping of a rejected WHATWG read/write onto the neutral API, driven with
 * the exact rejection reasons Chrome produces (no browser needed: the reasons are plain JS values).
 * The wrappers bound each read/write with `withTimeout`, so each test runs on the real event loop where
 * the rejected promise settles, not on the test's virtual clock.
 */
class BrowserStreamRejectionWasmTest {
    @Test
    fun write_stopSendingWithCode_isResetWithTheCode() =
        onEventLoop {
            val end = writeEndOf(stopSendingError(487))
            assertEquals(487L, ((end as End.PeerReset).code as WireCode).wire)
        }

    @Test
    fun write_chromeCodelessRemoteAbort_isResetWithNoCode() =
        onEventLoop {
            val end = writeEndOf(chromeRemoteAbort())
            assertEquals(EndCode.None, (end as End.PeerReset).code)
        }

    @Test
    fun write_sessionClosed_isNotAPeerReset() =
        onEventLoop {
            val end = writeEndOf(sessionClosedError())
            assertFalse(end is End.PeerReset, "a session close is not a stream abort: $end")
        }

    @Test
    fun write_localAbort_isNotAPeerReset() =
        onEventLoop {
            val end = writeEndOf(localAbort())
            assertFalse(end is End.PeerReset, "a local abort is not a peer abort: $end")
        }

    @Test
    fun write_afterAFailure_repeatsTheFailure() =
        onEventLoop {
            val stream = BrowserSendStream(rejectingWriter(stopSendingError(9)))
            val first = (stream.write("x".toReadBuffer()) as Outcome<Unit, Failure>).fold({ error("wrote") }, { it as End })
            val second = (stream.write("x".toReadBuffer()) as Outcome<Unit, Failure>).fold({ error("wrote") }, { it as End })
            assertSame(first, second)
        }

    @Test
    fun closeWrite_thenWrite_isWeFinished() =
        onEventLoop {
            val stream = BrowserSendStream(rejectingWriter(localAbort()))
            stream.closeWrite()
            assertSame(End.WeFinished, (stream.write("x".toReadBuffer())).fold({ error("wrote") }, { it as End }))
        }

    @Test
    fun read_resetStreamWithCode_carriesTheCode() =
        onEventLoop {
            val end = readEndOf(readRejectedWith(resetStreamError(487)))
            assertEquals(487L, ((end as End.PeerReset).code as WireCode).wire)
        }

    @Test
    fun read_chromeCodelessRemoteAbort_isResetWithNoCode() =
        onEventLoop {
            val end = readEndOf(readRejectedWith(chromeRemoteAbort()))
            assertEquals(EndCode.None, (end as End.PeerReset).code)
        }

    @Test
    fun read_resetWithCodeZero_isNotNone() =
        onEventLoop {
            val end = readEndOf(readRejectedWith(resetStreamError(0)))
            assertEquals(0L, ((end as End.PeerReset).code as WireCode).wire)
        }

    @Test
    fun read_sessionClosedWithNoEndWithinTheDeadline_isLostNotFinished() =
        onEventLoop {
            val end = readEndOf(BrowserReceiveStream(rejectingReader(sessionClosedError())).read(Deadline.Within(50.milliseconds)) { })
            assertTrue(end is End.Lost, "a rejected read is not the peer finishing: $end")
        }

    @Test
    fun read_sessionClosedBeforeTheSessionEndIsKnown_waitsForTheSessionsEnd() =
        onEventLoop {
            val sessionEnd = End.PeerClosed(EndCode.None, PeerReason.None)
            val ended = CompletableDeferred<End>()
            coroutineScope {
                val read = async { BrowserReceiveStream(rejectingReader(sessionClosedError()), ended).read { } }
                ended.complete(sessionEnd)
                assertSame(sessionEnd, readEndOf(read.await()))
            }
        }

    @Test
    fun read_sessionClosed_answersTheSessionsEnd() =
        onEventLoop {
            val sessionEnd = End.PeerClosed(EndCode.None, PeerReason.None)
            val ended = CompletableDeferred<End>().also { it.complete(sessionEnd) }
            val end = readEndOf(BrowserReceiveStream(rejectingReader(sessionClosedError()), ended).read { })
            assertSame(sessionEnd, end)
        }

    @Test
    fun read_localAbort_isNotFinished() =
        onEventLoop {
            val end = readEndOf(readRejectedWith(localAbort()))
            assertFalse(end is End.PeerFinished, "a rejected read is not the peer finishing: $end")
        }

    @Test
    fun read_doneIsTheOnlyPeerFinished() =
        onEventLoop {
            assertTrue(readEndOf(BrowserReceiveStream(doneReader()).read { }) is End.PeerFinished)
        }

    @Test
    fun read_afterAFailure_repeatsTheFailure() =
        onEventLoop {
            val stream = BrowserReceiveStream(rejectingReader(resetStreamError(487)))
            val first = readEndOf(stream.read { })
            val second = readEndOf(stream.read { })
            assertEquals(487L, ((second as End.PeerReset).code as WireCode).wire)
            assertSame(first, second)
        }

    @Test
    fun bidiRead_afterAFailure_repeatsTheFailureNotFinished() =
        onEventLoop {
            val stream = BrowserBidiStream(bidiOf(rejectingReader(sessionClosedError())))
            val first = readEndOf(stream.read(Deadline.Within(50.milliseconds)) { })
            val second = readEndOf(stream.read(Deadline.Within(50.milliseconds)) { })
            assertTrue(second is End.Lost, "a read after a failure repeats it: $second")
            assertSame(first, second)
        }

    private fun readEndOf(read: Outcome<Unit, Failure>): End = read.fold({ error("expected an end, read bytes") }, { it as End })

    private suspend fun writeEndOf(reason: JsAny): End =
        BrowserSendStream(rejectingWriter(reason)).write("x".toReadBuffer(), Deadline.Within(50.milliseconds)).fold({
            error("wrote")
        }, { it as End })

    private suspend fun readRejectedWith(reason: JsAny): Outcome<Unit, Failure> = BrowserReceiveStream(rejectingReader(reason)).read { }
}

private fun onEventLoop(block: suspend () -> Unit): TestResult = recordedTest { withContext(Dispatchers.Default) { block() } }

private fun rejectingWriter(reason: JsAny): WritableStreamDefaultWriterJs =
    js(
        "({ write: function () { return Promise.reject(reason); }, close: function () { return Promise.resolve(); }, " +
            "abort: function () { return Promise.resolve(); } })",
    )

private fun rejectingReader(reason: JsAny): ReadableStreamDefaultReaderJs =
    js("({ read: function () { return Promise.reject(reason); }, cancel: function () { return Promise.resolve(); } })")

/** blink `WebTransport::OnReceivedStopSending`: a WebTransportError carrying the peer's code. */
private fun stopSendingError(code: Int): JsAny =
    js("Object.assign(new DOMException('Received STOP_SENDING.', 'WebTransportError'), { source: 'stream', streamErrorCode: code })")

/** blink `WebTransport::OnReceivedResetStream`: a WebTransportError carrying the peer's code. */
private fun resetStreamError(code: Int): JsAny =
    js("Object.assign(new DOMException('Received RESET_STREAM.', 'WebTransportError'), { source: 'stream', streamErrorCode: code })")

/** blink `OutgoingStream::HandlePipeClosed` / `IncomingStream::ProcessClose`: a code-less NetworkError. */
private fun chromeRemoteAbort(): JsAny = js("new DOMException('The stream was aborted by the remote server', 'NetworkError')")

/** blink `WebTransport::OnClosed`: a session-sourced WebTransportError with no stream code. */
private fun sessionClosedError(): JsAny =
    js("Object.assign(new DOMException('The session is closed.', 'WebTransportError'), { source: 'session', streamErrorCode: null })")

/** blink `OutgoingStream::CreateAbortException(local)`: the page's own abort. */
private fun localAbort(): JsAny = js("new DOMException('The stream was aborted locally', 'AbortError')")

private fun doneReader(): ReadableStreamDefaultReaderJs =
    js(
        "({ read: function () { return Promise.resolve({ done: true, value: undefined }); }, cancel: function () { return Promise.resolve(); } })",
    )

private fun bidiOf(reader: ReadableStreamDefaultReaderJs): WebTransportBidirectionalStreamJs =
    js("({ readable: { getReader: function () { return reader; } }, writable: { getWriter: function () { return {}; } } })")
