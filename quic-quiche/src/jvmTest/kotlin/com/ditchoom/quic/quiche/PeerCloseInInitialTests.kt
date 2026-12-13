package com.ditchoom.quic.quiche

import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuichePairByHand.Datagram
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.Located
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A server that refuses a ClientHello answers with a CONNECTION_CLOSE in its Initial, as www.google.com does to a client
 * that offers h3 and no room for the server's control stream (RFC 9114 §6.2). The frame type it blames and its reason
 * phrase reach the client through quiche's C API, on a real quiche client.
 */
class PeerCloseInInitialTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aServersCloseInItsInitialReadsWithTheFrameItBlamedAndItsReasonPhrase() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val hello = pair.sends(pair.client).first()
                val initial = assertIs<Located.Long>(QuicPacketOpener.locate(hello.bytes, QUIC_ISSUED_CONN_ID_LEN).first())
                val (_, serverKeys) = QuicPacketOpener.initialKeys(initial.dcid)
                val close = QuicPacketOpener.sealInitial(initial.scid, SERVER_SCID, 0, closeFrame(), serverKeys)
                pair.deliver(listOf(Datagram(close, hello.clientEndpoint)), pair.client)

                val (read, reason) = pair.peerClose(pair.client)
                assertEquals(
                    QuichePeerClose.Transport(QuicError.ProtocolViolation, QuicCloseFrameType.Named(CRYPTO_FRAME), REASON.length),
                    read,
                )
                assertEquals(REASON, reason)
            } finally {
                pair.close()
            }
        }

    /** CONNECTION_CLOSE of type 0x1c (RFC 9000 §19.19): PROTOCOL_VIOLATION, blaming a CRYPTO frame, with [REASON]. */
    private fun closeFrame(): ByteArray {
        val reason = REASON.encodeToByteArray()
        return byteArrayOf(0x1c, PROTOCOL_VIOLATION, CRYPTO_FRAME.toByte(), reason.size.toByte()) + reason
    }

    private companion object {
        const val PROTOCOL_VIOLATION: Byte = 0x0a
        const val CRYPTO_FRAME = 0x06L
        const val REASON = "164:new unidirectional limit 0 decreases the current limit: 3"
        val SERVER_SCID = "5e5e5e5e5e5e5e5e".hexToBytes()
    }
}
