package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * How an app gets a [KeyPin]: from its text, from the 32 bytes of its hash, and from the certificate itself. The certificate is an EC P-256
 * one made with openssl; the expected pin is what `openssl x509 -pubkey | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary |
 * openssl base64` prints for it, which is what the documentation shows.
 */
class KeyPinTests {
    private val pem =
        """
        -----BEGIN CERTIFICATE-----
        MIIBYjCCAQigAwIBAgIUVvwXWmbqkRXrefkDskaa8V9/+J8wCgYIKoZIzj0EAwIw
        FzEVMBMGA1UEAwwMaG9tZS5leGFtcGxlMB4XDTI3MDEwMTE0NDQzNVoXDTM2MTIy
        OTE0NDQzNVowFzEVMBMGA1UEAwwMaG9tZS5leGFtcGxlMFkwEwYHKoZIzj0CAQYI
        KoZIzj0DAQcDQgAEK5KcKIOztZQGU21KB7ncG9VmjJYUTAfSIGYgMv0LYerpdt+j
        fa4azLE/1/D4Fi6sdRGBsup9k2knmZxsZY3+SKMyMDAwHQYDVR0OBBYEFAPTHXLq
        76S8qZ4Ah7Ecc+yOTUhTMA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAw
        RQIhAIpEPS5lY+M7dr4njGgkRnXnL5fLyDmy4NOu/sOF5YSVAiBufCcx5bQkK2VT
        rsSqddrwr5oU+TA8CFTBVP5otiNl2Q==
        -----END CERTIFICATE-----
        """.trimIndent()

    private val pinText = "sha256/iDwPRF5HbQ5ElRwKrfOigw3bF1WERznTQP9lYMkxreg="

    private fun pinOf(result: Outcome<KeyPin, NotAKeyPin>): KeyPin = result.fold({ it }, { fail("$it") })

    private fun failureOf(result: Outcome<KeyPin, NotAKeyPin>): NotAKeyPin = result.fold({ fail("read as $it") }, { it })

    @Test
    fun aCertificateInPemHasThePinThatOpensslPrints() = assertEquals(pinText, pinOf(KeyPin.ofCertificate(pem.toReadBuffer())).toString())

    @Test
    fun aCertificateInDerHasTheSamePin() {
        val body = pem.lines().filterNot { it.startsWith("-----") }.joinToString("")
        assertEquals(pinText, pinOf(KeyPin.ofCertificate(decodedBase64(body))).toString())
    }

    @Test
    fun ofAChainTheFirstCertificateCounts() {
        val chain = pem + "\n" + pem.replace("rsSq", "rsSr")
        assertEquals(pinText, pinOf(KeyPin.ofCertificate(chain.toReadBuffer())).toString())
    }

    @Test
    fun readingACertificateMovesNoPosition() {
        val buffer = pem.toReadBuffer()
        val before = buffer.position()
        pinOf(KeyPin.ofCertificate(buffer))
        assertEquals(before, buffer.position())
    }

    @Test
    fun theDigestOfACertificateKeyIsThePin() {
        val digest = BufferFactory.managed().allocate(32.bytes)
        "883c0f445e476d0e44951c0aadf3a2830ddb1755844739d340ff6560c931ade8".chunked(2).forEach { digest.writeByte(it.toInt(16).toByte()) }
        digest.resetForRead()
        assertEquals(pinText, pinOf(KeyPin.sha256(digest)).toString())
        assertEquals(32, digest.remaining())
    }

    @Test
    fun aDigestThatIsNot32BytesSaysHowManyItHad() {
        val digest = BufferFactory.managed().allocate(20.bytes)
        repeat(20) { digest.writeByte(1) }
        digest.resetForRead()
        val why = assertIs<NotAKeyPin.Digest>(failureOf(KeyPin.sha256(digest)))
        assertEquals(20.bytes, why.size)
        assertTrue("32 bytes" in "$why", "$why")
    }

    @Test
    fun bytesThatAreNoCertificateSaySo() {
        assertIs<NotAKeyPin.Certificate>(failureOf(KeyPin.ofCertificate("not a certificate".toReadBuffer())))
        assertIs<NotAKeyPin.Certificate>(
            failureOf(KeyPin.ofCertificate("-----BEGIN CERTIFICATE-----\n!!!!\n-----END CERTIFICATE-----".toReadBuffer())),
        )
        assertIs<NotAKeyPin.Certificate>(
            failureOf(KeyPin.ofCertificate(BufferFactory.managed().allocate(0.bytes).also { it.resetForRead() })),
        )
    }

    /** The finding: the text that SPKI pins have everywhere else, with no `sha256/`, was `NotAKeyPin(length=44)` and said nothing of what it was. */
    @Test
    fun aTextSaysWhatItLookedLikeAndWhatIsWanted() {
        val bare = pinText.removePrefix("sha256/")
        val why = assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse(bare)))
        assertEquals(PinTextShape.BareBase64, why.looksLike)
        assertTrue("sha256/" in why.wants && "44 characters" in why.wants, why.wants)
        assertEquals(PinTextShape.Hex, assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse("a".repeat(64)))).looksLike)
        assertEquals(PinTextShape.Pem, assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse(pem))).looksLike)
        assertEquals(PinTextShape.WrongLength, assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse("sha256/AAAA"))).looksLike)
        assertEquals(PinTextShape.OtherAlgorithm, assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse("sha1/" + "A".repeat(28)))).looksLike)
        assertEquals(PinTextShape.OtherSpelling, assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse(pinText.dropLast(2) + "h="))).looksLike)
        assertEquals(bare.length, assertIs<NotAKeyPin.Text>(failureOf(KeyPin.parse(bare))).length)
    }

    @Test
    fun sha256MatchesTheStandardOverEveryPaddingLength() {
        val expected =
            mapOf(
                0 to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                1 to "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb",
                55 to "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318",
                56 to "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a",
                63 to "7d3e74a05d7db15bce4ad9ec0658ea98e3f06eeecf16b4c6fff2da457ddc2f34",
                64 to "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb",
                65 to "635361c48bb9eab14198e76ea8ab7f1a41685d6ad62aa9146d301d4f17eb0ae0",
                119 to "31eba51c313a5c08226adf18d4a359cfdfd8d2e816b13f4af952f7ea6584dcfb",
                120 to "2f3d335432c70b580af0e8e1b3674a7c020d683aa5f73aaaedfdc55af904c21c",
                1000 to "41edece42d63e8d9bf515a9ba6932e1c20cbc9f5a5d134645adb5db1b9737ea3",
            )
        for ((length, hex) in expected) {
            val digest = sha256Of("a".repeat(length).toReadBuffer())
            val text =
                buildString {
                    while (digest.hasRemaining()) {
                        append(
                            digest
                                .readByte()
                                .toUByte()
                                .toString(16)
                                .padStart(2, '0'),
                        )
                    }
                }
            assertEquals(hex, text, "SHA-256 of $length bytes")
        }
    }
}
