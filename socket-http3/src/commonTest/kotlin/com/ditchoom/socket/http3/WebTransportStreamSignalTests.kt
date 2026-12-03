package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3StreamReader
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * Layer 0, draft-ietf-webtrans-http3-17 §4.3: `WT_STREAM` (0x41) has no length, so the frame reader refuses it on its type
 * alone, as the connection error `H3_FRAME_UNEXPECTED`, instead of waiting for a length that is not there.
 */
class WebTransportStreamSignalTests {
    @Test
    fun wtStreamAsAFrameTypeIsRefusedOnItsTypeAloneBeforeALengthArrives() =
        recordedTest {
            // The 2-byte 0x41 and nothing after it: a reader that wanted a length would wait out its deadline instead.
            val stream = H3Stream.incoming(peerStream(0, StalledStream(listOf(0x40, 0x41))), BufferFactory.Default, TransportConfig())
            val refused = assertFailsWith<Http3StreamException> { Http3StreamReader(stream).nextFrame(5.seconds) }

            assertEquals(Http3Violation.WebTransportStreamSignalOutOfPlace, refused.violation)
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, refused.errorCode)
        }

    @Test
    fun aWtStreamTypeInItsFourByteFormIsRefusedToo() =
        recordedTest {
            // The same type in a longer varint encoding (RFC 9000 §16 allows any): the value, not the bytes, is refused.
            val stream =
                H3Stream.incoming(
                    peerStream(0, StalledStream(listOf(0x80, 0x00, 0x00, 0x41))),
                    BufferFactory.Default,
                    TransportConfig(),
                )
            val refused = assertFailsWith<Http3StreamException> { Http3StreamReader(stream).nextFrame(5.seconds) }

            assertEquals(Http3Violation.WebTransportStreamSignalOutOfPlace, refused.violation)
        }
}
