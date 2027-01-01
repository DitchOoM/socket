package com.ditchoom.tcp

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.NotAKeyPin
import com.ditchoom.transport.tls.NotRoots
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.trusttable.CertificateCheckTable
import com.ditchoom.trusttable.TableCertificates
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** A [CertificateCheck] and its parts as values: what they are made of, what they refuse, and when two are the same. */
class CertificateCheckValueTests {
    private val authority = TableCertificates.AUTHORITY_PEM
    private val good = TableCertificates.GOOD

    @Test
    fun rootsAreMadeOfAuthoritiesAlone() {
        assertEquals(1, roots(authority).certificates.size)
        assertEquals(1, roots(authority + authority).certificates.size, "each once")
        assertEquals(1, roots("a comment\n$authority\nanother").certificates.size)
        assertEquals(NotRoots.NoCertificate, why(""))
        assertEquals(NotRoots.NoCertificate, why("hello"))
        assertEquals(NotRoots.NotAnAuthority(1), why(authority + good.chainPem))
        assertEquals(NotRoots.NotAnAuthority(0), why(TableCertificates.SELF_SIGNED.chainPem))
        assertEquals(NotRoots.Unreadable(1), why(authority + authority.substringBefore("-----END")))
        assertEquals(NotRoots.Unreadable(0), why("-----BEGIN CERTIFICATE-----\nMAA=\n-----END CERTIFICATE-----\n"))
        assertEquals(NotRoots.Unreadable(0), why("-----BEGIN CERTIFICATE-----\n?*#!\n-----END CERTIFICATE-----\n"))
    }

    /** `cA` written out as FALSE, where DER leaves it out: the authority with that one byte changed. */
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun aWrittenOutNoIsANo() {
        val der = Base64.decode(authority.lines().filterNot { it.startsWith("-----") }.joinToString(""))
        val yes = listOf(0x30, 0x03, 0x01, 0x01, 0xFF)
        val at = der.asList().windowed(yes.size).indexOfFirst { found -> found.map { it.toInt() and 0xFF } == yes }
        der[at + yes.size - 1] = 0
        assertEquals(NotRoots.NotAnAuthority(0), why("-----BEGIN CERTIFICATE-----\n${Base64.encode(der)}\n-----END CERTIFICATE-----\n"))
    }

    @Test
    fun aPemTextIsReadWhereItStandsAndMayBeFreedThen() {
        val pem = authority.toReadBuffer()
        val before = pem.position()
        TrustedRoots.only(pem).fold({ }, { fail("$it") })
        assertEquals(before, pem.position())
    }

    @Test
    fun aPinIsReadAsItIsWritten() {
        val text = "sha256/afwiKY3RxoMmLkuRW1l7QsPZTJPwDS2pdDROQjXw8ig="
        assertEquals(text, KeyPin.parse(text).fold({ "$it" }, { fail("$it") }))
        // Without its prefix or its padding, too short, too long, not base64, and another spelling of the same 32 bytes.
        for (wrong in listOf(
            "",
            text.drop(7),
            text.dropLast(1),
            "sha256/AAAA",
            text + "AAAA",
            text.replace('8', '?'),
            text.dropLast(2) + "h=",
        )) {
            assertEquals(wrong.length, KeyPin.parse(wrong).fold({ fail("$wrong was read as $it") }, { (it as NotAKeyPin.Text).length }))
        }
    }

    /** A session is won under one check and resumed under an equal one: two that ask something else are never equal. */
    @Test
    fun twoChecksAreEqualWhenTheyAskTheSame() {
        val rows = CertificateCheckTable.rows()
        for ((i, one) in rows.withIndex()) {
            for ((j, other) in rows.withIndex()) if (i != j) assertNotEquals(one.check, other.check, "${one.name} / ${other.name}")
        }
        // Made anew, those without a verifier's own state are the same.
        assertEquals(rows.map { it.check }, CertificateCheckTable.rows().map { it.check })
        assertEquals(rows.map { it.check.hashCode() }, CertificateCheckTable.rows().map { it.check.hashCode() })
        assertNotEquals<TrustedRoots>(roots(authority), TrustedRoots.systemAnd(authority.toReadBuffer()).fold({ it }, { fail("$it") }))
    }

    @Test
    fun aWithReplacesWhatWasThere() {
        val a = KeyPins.of(good.keyPin())
        val b = KeyPins.of(TableCertificates.ANOTHER_KEY.keyPin())
        assertEquals(
            CertificateCheck.Required.Default.withPins(b),
            CertificateCheck.Required.Default
                .withPins(a)
                .withPins(b),
        )
        assertEquals(
            CertificateCheck.Required.Default,
            CertificateCheck.Required.Default
                .withHostnameCheck(HostnameCheck.Skipped)
                .withHostnameCheck(HostnameCheck.Required),
        )
    }

    /** What a log prints of a check names no protocol: it fits them all. */
    @Test
    fun noWordOfACheckNamesAProtocol() {
        for (row in CertificateCheckTable.rows()) {
            // A pin's text is random: one had "tCP" in it.
            val words = "${row.check}".replace(Regex("sha256/[A-Za-z0-9+/=]+"), "a pin")
            assertTrue(listOf("tcp", "quic", "http").none { words.contains(it, ignoreCase = true) }, words)
        }
    }

    private fun roots(pem: String): TrustedRoots.Only = made(pem).fold({ it }, { fail("$it") })

    private fun why(pem: String): NotRoots = made(pem).fold({ fail("made $it of it") }, { it })

    private fun made(pem: String): Outcome<TrustedRoots.Only, NotRoots> = TrustedRoots.only(pem.toReadBuffer())
}
