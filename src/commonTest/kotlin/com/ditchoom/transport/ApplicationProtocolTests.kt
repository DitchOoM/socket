package com.ditchoom.transport

import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.InvalidApplicationProtocol
import com.ditchoom.transport.tls.InvalidApplicationProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ApplicationProtocolTests {
    @Test
    fun constantsAreTheRegisteredNames() {
        assertEquals("h2", ApplicationProtocol.Http2.name)
        assertEquals("http/1.1", ApplicationProtocol.Http1.name)
        assertEquals("h3", ApplicationProtocol.Http3.name)
    }

    @Test
    fun anEmptyNameIsRefused() {
        assertEquals(InvalidApplicationProtocol.Empty, refusal { ApplicationProtocol("") })
    }

    @Test
    fun lengthIsCountedInUtf8Octets() {
        assertEquals(255, ApplicationProtocol("a".repeat(255)).octets)
        assertEquals(InvalidApplicationProtocol.TooLong(256), refusal { ApplicationProtocol("a".repeat(256)) })
        // é is two octets: 127 of them fit, 128 do not.
        assertEquals(254, ApplicationProtocol("é".repeat(127)).octets)
        assertEquals(InvalidApplicationProtocol.TooLong(256), refusal { ApplicationProtocol("é".repeat(128)) })
        // A supplementary character is one pair of UTF-16 units and four octets.
        assertEquals(4, ApplicationProtocol("😀").octets)
    }

    @Test
    fun anUnpairedSurrogateIsRefused() {
        // From char codes: Kotlin/JS can compile a lone-surrogate literal to "?".
        assertEquals(InvalidApplicationProtocol.UnpairedSurrogate(1), refusal { ApplicationProtocol("h" + Char(0xD83D)) })
        assertEquals(InvalidApplicationProtocol.UnpairedSurrogate(0), refusal { ApplicationProtocol(Char(0xDE00) + "h") })
    }

    @Test
    fun anOfferTooLongForAClientHelloIsRefused() {
        val name = ApplicationProtocol("a".repeat(255))
        // 256 names of 1 + 255 octets = 65536, one more than the list's 16-bit length holds.
        val offer = List(256) { name }
        assertEquals(
            InvalidApplicationProtocol.OfferTooLong(65536),
            refusal { TlsConfig.Default.withApplicationProtocols(offer) },
        )
        assertEquals(
            255,
            TlsConfig.Default
                .withApplicationProtocols(offer.drop(1))
                .applicationProtocols.size,
        )
    }

    @Test
    fun aConfigKeepsItsOfferInOrder() {
        val config = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol.Http2, ApplicationProtocol.Http1))
        assertEquals(listOf(ApplicationProtocol.Http2, ApplicationProtocol.Http1), config.applicationProtocols)
        assertEquals(true, config.isInsecure())
        assertEquals(emptyList(), TlsConfig.Default.applicationProtocols)
    }

    private fun refusal(block: () -> Unit): InvalidApplicationProtocol =
        assertFailsWith<InvalidApplicationProtocolException> { block() }.reason
}
