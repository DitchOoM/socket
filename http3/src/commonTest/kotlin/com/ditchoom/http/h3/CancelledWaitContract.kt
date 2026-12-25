@file:OptIn(InternalQuicApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.WaitEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlin.test.assertSame

/**
 * What a QUIC stream or connection owes a caller whose job is cancelled while it waits: that job's own cancellation, the very object,
 * because HTTP/3 tells who ended a wait by it. The fakes and quiche are held to the same rows, so a test over a fake says what
 * quiche does.
 */
internal object CancelledWaitContract {
    /** [stream]'s peer sends nothing and reads nothing. [filler] is written until the stream has no room. */
    suspend fun aStreamsWaits(
        scope: CoroutineScope,
        stream: QuicStream,
        filler: ReadBuffer,
    ) {
        val forEver = Deadline.UntilClosed
        val reads = stream.receive.seam
        scope.endsAsItsJobWas("a read") { reads.readNext(forEver) }
        scope.endsAsItsJobWas("a keeping read") { reads.readNextKeeping(WaitEnd.Never, ReadAtLeast.Any) }
        scope.endsAsItsJobWas("a write") {
            while (true) {
                filler.position(0)
                stream.send.seam.write(filler, SendEnd.More, forEver)
            }
        }
    }

    /** [connection]'s peer gives no credit for another bidirectional stream and opens none. */
    suspend fun aConnectionsWaits(
        scope: CoroutineScope,
        connection: QuicConnection,
    ) {
        scope.endsAsItsJobWas("an open") { connection.open(Deadline.UntilClosed) }
        scope.endsAsItsJobWas("an accept") { connection.acceptEach { } }
    }

    private suspend fun CoroutineScope.endsAsItsJobWas(
        what: String,
        wait: suspend () -> Unit,
    ) {
        val ended = CompletableDeferred<Throwable>()
        val waiting =
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    wait()
                    ended.complete(AssertionError("$what came back"))
                } catch (thrown: Throwable) {
                    ended.complete(thrown)
                }
            }
        val why = TheJobsOwn()
        waiting.cancel(why)
        assertSame<Throwable>(why, ended.await(), "$what whose caller's job was cancelled")
    }

    /** Never copied for a stack trace: the wait must end with this object. */
    private class TheJobsOwn :
        CancellationException("this job's own"),
        CopyableThrowable<TheJobsOwn> {
        override fun createCopy(): TheJobsOwn? = null
    }
}
