package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import kotlin.time.Duration

/*
 * The 5.0 stream verbs a test drives a 0-RTT block's streams with: what an open made, a whole message with its end, and
 * a reply read to its end. Each fails the test on any other outcome.
 */

/** The stream the open made, or the block's value; the test fails when no stream was opened. */
internal fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

/** Writes every remaining byte of [bytes] and the stream's end within [deadline]; the test fails unless all were taken. */
internal suspend fun QuicSendStream.sendAndFinish(
    bytes: ReadBuffer,
    deadline: Duration,
) {
    val written = seam.write(bytes, SendEnd.Finish, Deadline.Within(deadline))
    if (written != StreamWrite.Written) throw AssertionError("stream ${id.id} was not written: $written")
}

/** Finishes the stream with nothing more to send; the test fails unless the end was taken. */
internal suspend fun QuicSendStream.finishOrFail() {
    val finished = seam.writeEnd()
    if (finished != StreamWrite.Written) throw AssertionError("stream ${id.id} was not finished: $finished")
}

/** Every byte of the stream up to the peer's end, as UTF-8, each read waiting at most [deadline]. */
internal suspend fun QuicReceiveStream.readText(deadline: Duration): String {
    val text = StringBuilder()
    while (true) {
        seam.read(Deadline.Within(deadline)) { text.append(it.readText(it.remaining())) }.fold(
            { },
            { why ->
                if (why == ScopedRead.End.PeerFinished) return text.toString()
                throw AssertionError("stream ${id.id} ended $why after '$text'")
            },
        )
    }
}
