package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.SeamSendStream
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** The session ends beside a `closeWrite` of one of its streams, before and after QUIC took the finish. */
class WebTransportFinishAtTheEndTests {
    /** A sending stream on which [meanwhile] happens while QUIC takes the finish. */
    private class Finishes : SeamSendStream() {
        val resets = ArrayList<QuicAppErrorCode>()
        var meanwhile: () -> Unit = {}
        override val id = QuicStreamId(4)
        override val writePolicy: Deadline = Deadline.UntilClosed

        override suspend fun write(
            bytes: ReadBuffer,
            end: SendEnd,
            policy: Deadline,
        ): StreamWrite = StreamWrite.Written

        override suspend fun <T> writeValue(
            value: T,
            encoder: Encoder<T>,
            end: SendEnd,
            policy: Deadline,
        ): StreamWrite = writeEnd(policy)

        override fun <T> tryWriteValue(
            value: T,
            encoder: Encoder<T>,
            end: SendEnd,
        ): StreamSend = throw UnsupportedOperationException()

        override suspend fun writeEnd(policy: Deadline): StreamWrite {
            meanwhile()
            return StreamWrite.Written
        }

        override fun tryWriteEnd(): StreamSend = StreamSend.Queued

        override fun reset(code: QuicAppErrorCode) {
            resets += code
        }
    }

    private val quic = Finishes()
    private val table = WebTransportSessions(WebTransportSessionLimit(8u), QuicLink(FakeQuicConnection(), TransportConfig.Default))
    private val session = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
    private val live = LiveStream(session, RawStream.SendOnly(quic))
    private val stream = SessionSendStream(quic, live, HeaderDue.Clear)

    private fun theSessionEnds() {
        session.settle(OVER)
        live.sessionEnded(WebTransportWire.WT_SESSION_GONE)
    }

    /** The end finds the direction open and resets it: QUIC drops what it had, so the app is not told that all of it went. */
    @Test
    fun aFinishTheSessionsEndResetIsNotAnsweredOk() =
        recordedTest {
            quic.meanwhile = ::theSessionEnds
            assertEquals(Outcome.failed(OVER.end), stream.closeWrite())
            assertEquals(listOf(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE)), quic.resets)
        }

    @Test
    fun aStreamWhoseFinishWasAnsweredOkIsNotReset() =
        recordedTest {
            assertEquals(Outcome.Ok, stream.closeWrite())
            theSessionEnds()
            assertEquals(emptyList(), quic.resets)
            assertEquals(Outcome.Ok, stream.closeWrite())
        }

    /** The block's cut takes the direction as the session's end does. */
    @Test
    fun aFinishTheBlocksCutResetIsNotAnsweredOk() =
        recordedTest {
            quic.meanwhile = { live.cutSend(CUT) }
            val end = stream.closeWrite().fold({ fail("a finish that was reset is answered Ok") }, { it })
            assertEquals(WebTransportAppErrorCode.None.end, assertIs<End.WeReset>(end).code)
            assertEquals(listOf(QuicAppErrorCode(CUT)), quic.resets)
        }

    private companion object {
        val OVER = SessionOver.weClosed(0u, "")
        const val CUT = 7L
    }
}
