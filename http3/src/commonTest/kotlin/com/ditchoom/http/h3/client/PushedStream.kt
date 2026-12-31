@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.PeerConnectionGone
import com.ditchoom.http.h3.PeerSees
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A request stream the test feeds: reads wait until a chunk is pushed, and what the client wrote, reset and finished is kept. */
internal class PushedStream :
    OwnedStream,
    PeerSees {
    private val inbound = Channel<Outcome<ReadBuffer, Failure>>(Channel.UNLIMITED)
    val written = mutableListOf<Int>()
    var resetCode: Long? = null

    /** The code of the client's STOP_SENDING, or null if it never stopped reading. */
    var stopCode: Long? = null
        private set
    var finished = false
        private set

    /** Completed when the client finished (FIN) or reset what it sends: the moment its upload is over. */
    val sendingOver = CompletableDeferred<Unit>()
    override val isOpen: Boolean get() = true
    override val readPolicy: Deadline = Deadline.Within(15.seconds)
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    fun push(bytes: List<Int>) {
        inbound.trySend(H3Wire.chunk(bytes))
    }

    /** The peer resets the stream with [code]: the client's read ends with the peer's reset. */
    fun resetByPeer(code: Long) {
        inbound.trySend(Outcome.failed(End.PeerReset(QuicAppErrorCode(code))))
    }

    /** The link under the stream is gone: the client's read ends with a loss, not with a reset or a finish. */
    fun lose() {
        inbound.close(PeerConnectionGone(QuicConnectionEnd.Network.Gone.NoNetwork))
    }

    fun finish() {
        inbound.trySend(Outcome.failed(End.PeerFinished))
    }

    private var quiet = false

    /** The peer says nothing more: a read from now on waits until its deadline. */
    fun goesQuiet() {
        quiet = true
    }

    private var cancelledWith: (Throwable) -> Throwable = { it }

    /** A read whose caller is cancelled ends with [thrown] instead of the caller's own cancellation. */
    fun throwsWhenCancelled(thrown: Throwable) {
        cancelledWith = { thrown }
    }

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
        try {
            if (quiet) withTimeout(deadline) { awaitCancellation() } else inbound.receive()
        } catch (cancelled: CancellationException) {
            throw cancelledWith(cancelled)
        }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        val n = buffer.remaining()
        repeat(n) { written += buffer.readByte().toInt() and 0xFF }
        return WriteResult.Wrote.of(n, 0)
    }

    override fun written(
        bytes: ReadBuffer,
        fin: Boolean,
    ) {
        repeat(bytes.remaining()) { written += bytes.readByte().toInt() and 0xFF }
        if (fin) {
            finished = true
            sendingOver.complete(Unit)
        }
    }

    override fun stopped(code: Long) {
        stopCode = code
    }

    override fun finished() {
        finished = true
        sendingOver.complete(Unit)
    }

    override fun reset(code: Long) {
        resetCode = code
        sendingOver.complete(Unit)
    }

    override suspend fun close() = Unit

    /** The payloads of the DATA frames written, in order: the request's content as the server received it. */
    fun content(): String {
        val out = StringBuilder()
        var at = 0

        fun varint(): Long {
            val first = written[at++]
            var value = (first and 0x3F).toLong()
            repeat((1 shl (first ushr 6)) - 1) { value = (value shl 8) or written[at++].toLong() }
            return value
        }
        while (at < written.size) {
            val type = varint()
            val length = varint().toInt()
            if (type == 0L) for (i in 0 until length) out.append(written[at + i].toChar())
            at += length
        }
        return out.toString()
    }
}
