package com.ditchoom.quic.trust

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.transport.tls.ClientTrust
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** The certificates of a PEM text, whatever is around them, and what [QuicCertificateCheck.Required.withRoots] keeps of the caller's buffer. */
class PemCertificatesTests {
    private fun block(body: String) = "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"

    @Test
    fun eachBlockIsOneCertificateAndTheRestIsLeftOut() {
        val text =
            "subject=one\n" + block("AAAA") + "\n# two\n" + block("BBBB") + "-----BEGIN PRIVATE KEY-----\nCCCC\n-----END PRIVATE KEY-----\n"
        assertEquals(listOf(block("AAAA"), block("BBBB")), pemCertificates(text.toReadBuffer()))
    }

    @Test
    fun textWithoutACertificateHasNone() {
        assertEquals(emptyList(), pemCertificates("".toReadBuffer()))
        assertEquals(emptyList(), pemCertificates("-----BEGIN PRIVATE KEY-----\nCCCC\n-----END PRIVATE KEY-----\n".toReadBuffer()))
    }

    /** Left out, it would trust less than was asked for and say nothing; kept, loading it fails. */
    @Test
    fun aCertificateThatNeverEndsIsKeptAsItIs() {
        assertEquals(
            listOf(block("AAAA"), "-----BEGIN CERTIFICATE-----\nBB\n"),
            pemCertificates(
                (
                    block("AAAA") +
                        "-----BEGIN CERTIFICATE-----\nBB"
                ).toReadBuffer(),
            ),
        )
    }

    @Test
    fun theOptionsKeepTheAnchorsWhenTheCallersBufferIsReused() {
        val buffer = BufferFactory.Default.allocate(200.bytes)
        buffer.writeText(block("AAAA"))
        buffer.resetForRead()
        val options =
            QuicClientOptions.Default.withCertificateCheck(
                QuicCertificateCheck.Required.Default.withRoots(ClientTrust.Anchors(buffer)),
            )
        val same =
            QuicClientOptions.Default.withCertificateCheck(
                QuicCertificateCheck.Required.Default.withRoots(ClientTrust.Anchors(block("AAAA").toReadBuffer())),
            )
        assertEquals(0, buffer.position(), "the caller's position does not move")
        for (i in 0 until buffer.limit()) buffer[i] = 0.toByte()
        assertEquals(
            listOf(block("AAAA")),
            assertIs<ServerRoots.Anchors>(assertIs<QuicCertificateCheck.Required>(options.certificateCheck).roots).certificates,
        )
        assertEquals(same, options)
        assertNotEquals(QuicClientOptions.Default, options)
        assertEquals(
            QuicClientOptions.Default,
            options.withCertificateCheck(QuicCertificateCheck.Required.Default.withRoots(ClientTrust.System)),
        )
    }
}
