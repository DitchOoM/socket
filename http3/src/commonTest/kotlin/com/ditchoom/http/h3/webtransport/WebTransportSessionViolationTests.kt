package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.RunningSession
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.closeCapsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.drainCapsule
import com.ditchoom.http.h3.runSession
import com.ditchoom.http.h3.utf8
import com.ditchoom.http.h3.varint
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Layer 1, draft-17 §6 and RFC 9297 §3.3: a CONNECT stream that breaks the rules ends its session with the rule it broke. */
class WebTransportSessionViolationTests {
    private suspend fun RunningSession.violatedWith(
        violation: Http3Violation,
        code: Long = Http3ErrorCode.MESSAGE_ERROR,
    ) {
        assertEquals<Any>(violation, end.await().end)
        assertEquals(listOf(EndpointDid.Reset(code), EndpointDid.Stopped(code)), peer.did)
        assertEquals(0, table.size)
        assertEquals(0, counted.outstanding())
    }

    @Test
    fun aCloseCapsuleShorterThanItsCodeIsAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(capsule(0x2843, listOf(0, 0, 1))))
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort)
        }

    @Test
    fun aCloseReasonThatIsNotUtf8IsAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1, listOf(0xC3, 0x28))))
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8())
        }

    @Test
    fun aCloseReasonOver1024BytesIsAViolationAsSoonAsItsLengthIsRead() =
        recordedTest {
            val running = runSession()
            // Only the header arrives: the length alone convicts it, and nothing of the reason is held.
            running.peer.send(dataFrame(varint(0x2843) + varint(4L + 1025)))
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong(1025.bytes))
        }

    @Test
    fun bytesAfterACloseCapsuleAreAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1) + drainCapsule))
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportBytesAfterClose)
        }

    @Test
    fun aFrameAfterACloseCapsuleIsAViolation() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1)) + varint(0x21) + varint(0))
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportBytesAfterClose)
        }

    @Test
    fun aHeadersFrameOnTheConnectStreamIsUnexpected() =
        recordedTest {
            val running = runSession()
            running.peer.send(listOf(0x01, 0x02, 0x00, 0x00))
            running.violatedWith(
                Http3Violation.Placement.UnexpectedFrame(0x01, Http3FrameContext.WEBTRANSPORT_CONNECT_STREAM),
                Http3ErrorCode.FRAME_UNEXPECTED,
            )
        }

    @Test
    fun theWebTransportStreamSignalOnTheConnectStreamIsUnexpected() =
        recordedTest {
            val running = runSession()
            running.peer.send(varint(0x41) + varint(0))
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace, Http3ErrorCode.FRAME_UNEXPECTED)
        }

    @Test
    fun aReservedHttp2FrameTypeOnTheConnectStreamIsUnexpected() =
        recordedTest {
            val running = runSession()
            running.peer.send(listOf(0x02, 0x00))
            running.violatedWith(
                Http3Violation.Placement.ReservedHttp2Frame(0x02),
                Http3ErrorCode.FRAME_UNEXPECTED,
            )
        }

    @Test
    fun aFinInsideACapsuleIsATruncatedCapsule() =
        recordedTest {
            val running = runSession()
            running.peer.send(dataFrame(closeCapsule(1, utf8("cut")).dropLast(2)))
            running.peer.fin()
            running.violatedWith(Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(8.bytes))
        }

    @Test
    fun aFinInsideAFrameIsATruncatedFrame() =
        recordedTest {
            val running = runSession()
            running.peer.send(listOf(0x00, 0x05, 0x01))
            running.peer.fin()
            running.violatedWith(
                Http3Violation.Frame.FrameTruncatedAtEnd(3.bytes),
                Http3ErrorCode.FRAME_ERROR,
            )
        }
}
