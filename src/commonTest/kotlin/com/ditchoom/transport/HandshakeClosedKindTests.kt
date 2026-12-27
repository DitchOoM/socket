package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureKind
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a server that ended the handshake with a QUIC transport error (RFC 9000 section 20.1) is to the caller: every number the RFC gives has its line. */
class HandshakeClosedKindTests {
    private val dialed = Dialed.Target(Dial("example.test", 443))

    @Test
    fun everyCodeOfTheRfcHasItsKind() {
        fun kind(code: Long) = TransportFailure.Connect.HandshakeClosedByPeer(dialed, code, "").kind
        val said = (0x0L..0x11L).groupBy({ kind(it) }, { "0x${it.toString(16)}" })
        assertEquals(
            mapOf<FailureKind, List<String>>(
                // No error, a token it does not know any more, a close of its application (10.2.3), an AEAD limit, no path: a restart does these.
                FailureKind.noConnection to listOf("0x0", "0xb", "0xc", "0xf", "0x10"),
                FailureKind.peerBroken to listOf("0x1"),
                FailureKind.busy to listOf("0x2"),
                FailureKind.unexpected to listOf("0x3", "0x4", "0x5", "0x6", "0x7", "0x8", "0x9", "0xa", "0xd", "0xe"),
                FailureKind.declined to listOf("0x11"),
            ),
            said,
        )
    }

    /** What the number means is the application protocol's to say, and it is not asked here: nobody knows whose fault it is. */
    @Test
    fun aCloseByTheServersApplicationIsNoConnection() {
        for (code in listOf(0L, 0x100L, 0x107L, 0x10cL)) {
            val closed = TransportFailure.Connect.HandshakeClosedByPeerApplication(dialed, code, "")
            assertEquals<FailureKind>(FailureKind.noConnection, closed.kind)
        }
    }
}
