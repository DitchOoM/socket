package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.RunningSession
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.outstanding
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.http.h3.varint
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Layer 1, draft-17 §6 and RFC 9297 §3.3: a CONNECT stream that breaks the rules ends its session as [WebTransportSessionEnd.PeerViolated]. */
class WebTransportSessionViolationTests {
    private suspend fun RunningSession.violatedWith(
        violation: WebTransportViolation,
        code: Long = Http3ErrorCode.MESSAGE_ERROR,
    ) {
        assertEquals(WebTransportSessionEnd.PeerViolated(violation), end.await())
        assertEquals(listOf(EndpointDid.Reset(code), EndpointDid.Stopped(code)), peer.did)
        assertEquals(0, table.size)
        assertEquals(0, pool.outstanding())
    }

    @Test
    fun aCloseCapsuleShorterThanItsCodeIsAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(capsule(0x2843, listOf(0, 0, 1))))
            running.violatedWith(WebTransportViolation.CloseTooShort(3.bytes))
        }

    @Test
    fun aCloseReasonThatIsNotUtf8IsAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1, listOf(0xC3, 0x28))))
            running.violatedWith(WebTransportViolation.ReasonNotUtf8)
        }

    @Test
    fun aCloseReasonOver1024BytesIsAViolationAsSoonAsItsLengthIsRead() =
        recordedTest {
            val running = runSession()
            // Only the header arrives: the length alone convicts it, and nothing of the reason is held.
            running.peer.send(dataFrame(varint(0x2843) + varint(4L + 1025)))
            running.violatedWith(WebTransportViolation.ReasonTooLong(1025.bytes))
        }

    @Test
    fun bytesAfterACloseCapsuleAreAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1) + drainCapsule))
            running.violatedWith(WebTransportViolation.BytesAfterClose)
        }

    @Test
    fun aFrameAfterACloseCapsuleIsAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1)) + varint(0x21) + varint(0))
            running.violatedWith(WebTransportViolation.BytesAfterClose)
        }

    @Test
    fun aHeadersFrameOnTheConnectStreamIsUnexpected() =
        recordedTest {
            val running = runSession()
            running.peer.send(listOf(0x01, 0x02, 0x00, 0x00))
            running.violatedWith(WebTransportViolation.FrameOnConnectStream(0x01), Http3ErrorCode.FRAME_UNEXPECTED)
        }

    @Test
    fun theWebTransportStreamSignalOnTheConnectStreamIsUnexpected() =
        recordedTest {
            val running = runSession()
            running.peer.send(varint(0x41) + varint(0))
            running.violatedWith(WebTransportViolation.FrameOnConnectStream(0x41), Http3ErrorCode.FRAME_UNEXPECTED)
        }

    @Test
    fun aReservedHttp2FrameTypeOnTheConnectStreamIsUnexpected() =
        recordedTest {
            val running = runSession()
            running.peer.send(listOf(0x02, 0x00))
            running.violatedWith(
                WebTransportViolation.Framing(Http3Violation.ReservedHttp2Frame(0x02)),
                Http3ErrorCode.FRAME_UNEXPECTED,
            )
        }

    @Test
    fun aFinInsideACapsuleIsATruncatedCapsule() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1, utf8("cut")).dropLast(2)))
            running.peer.fin()
            running.violatedWith(WebTransportViolation.CapsuleTruncated(8.bytes))
        }

    @Test
    fun aFinInsideAFrameIsATruncatedFrame() =
        recordedTest {
            val running = runSession()
            running.peer.send(listOf(0x00, 0x05, 0x01))
            running.peer.fin()
            running.violatedWith(
                WebTransportViolation.Framing(Http3Violation.FrameTruncatedAtEnd(3.bytes)),
                Http3ErrorCode.FRAME_ERROR,
            )
        }
}
