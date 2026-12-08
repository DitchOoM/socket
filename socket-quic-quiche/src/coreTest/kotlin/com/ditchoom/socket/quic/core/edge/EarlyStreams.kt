package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamOpen
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.read
import kotlin.time.Duration

/*
 * The 5.0 stream verbs a test drives a 0-RTT block's streams with: what an open made, a whole message with its end, and
 * a reply read to its end. Each fails the test on any other outcome.
 */

/** The stream the open made, or the block's value; the test fails when no stream was opened. */
internal fun <S> StreamOpen<S>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

/** Writes every remaining byte of [bytes] and the stream's end within [deadline]; the test fails unless all were taken. */
internal suspend fun QuicSendStream.sendAndFinish(
    bytes: ReadBuffer,
    deadline: Duration,
) {
    val written = seam.write(bytes, SendEnd.Finish, WritePolicy.Bounded(deadline))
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
        seam.read(ReadPolicy.Bounded(deadline)) { text.append(it.readString(it.remaining(), Charset.UTF8)) }.fold(
            { },
            { why ->
                if (why == ScopedRead.End.PeerFinished) return text.toString()
                throw AssertionError("stream ${id.id} ended $why after '$text'")
            },
        )
    }
}
