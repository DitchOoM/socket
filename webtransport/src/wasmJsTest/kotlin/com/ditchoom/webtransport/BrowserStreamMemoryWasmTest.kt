@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.io.Deadline
import com.ditchoom.io.queue
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a browser stream's writes keep for reuse goes back when its sending direction is over, however that ends. */
class BrowserStreamMemoryWasmTest {
    private fun ended(
        refused: Boolean = false,
        end: suspend (BrowserSendStream, CompletableDeferred<End>) -> Unit,
    ) = recordedTest {
        withContext(Dispatchers.Default) {
            for (codec in listOf(true, false)) {
                val memory = CountsOut()
                val session = CompletableDeferred<End>()
                val stream = BrowserSendStream(writer(refused), session, memory)
                (if (codec) stream.queue(7, Number) else stream.write { writeInt(7) }).fold({ }, { })
                stream.scopedSends.flushed(Deadline.UntilClosed)
                end(stream, session)
                assertTrue(memory.taken > 0, "the stream took no memory, so the test measures nothing")
                assertEquals(0, memory.out, "kept, value with a codec: $codec")
            }
        }
    }

    @Test
    fun aFinishedStreamKeepsNothing() = ended { stream, _ -> stream.closeWrite().fold({ }, { error("$it") }) }

    @Test
    fun aResetStreamKeepsNothing() = ended { stream, _ -> stream.reset(WebTransportAppErrorCode(3u)) }

    @Test
    fun aStreamWhoseWriteWasRefusedKeepsNothing() = ended(refused = true) { _, _ -> }

    @Test
    fun aStreamWhoseSessionEndedKeepsNothing() = ended { _, session -> session.complete(End.PeerFinished) }
}

private fun writer(refused: Boolean): WritableStreamDefaultWriterJs =
    js(
        "({ write: function () { return refused ? Promise.reject(new Error('stopped')) : Promise.resolve(); }, " +
            "close: function () { return Promise.resolve(); }, abort: function () { return Promise.resolve(); } })",
    )
