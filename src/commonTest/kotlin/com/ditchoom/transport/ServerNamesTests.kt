package com.ditchoom.transport

import com.ditchoom.address.Host
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The rule that says whether a certificate is for the server dialled, and what a refusal says. */
class ServerNamesTests {
    @Test
    fun everyRowOfTheTableHolds() {
        for (row in ServerNamesTable.rows) {
            val names =
                row.names.mapNotNull {
                    when (it) {
                        is San.Dns -> CertifiedName.Dns(it.text)
                        is San.Address -> CertifiedName.Address(addressText(it.hex))
                        is San.Uri, is San.Email -> null
                    }
                }
            val verdict = serverNameVerdict(names, Host(row.host).certificateHost)
            assertEquals(row.covered, verdict is ServerNameVerdict.Covered, "$row".take(200))
        }
    }

    /** U+212A, the Kelvin sign, is k in lower case: a reader that gives it gives no name of a server. */
    @Test
    fun aLetterOutsideAsciiIsNoLetterOfAName() {
        said("bank.test", "ban\u212a.test")
        said("a.bank.test", "*.ban\u212a.test")
    }

    @Test
    fun aRefusalSaysBothNames() {
        assertEquals("The certificate is not for a.test: it is for b.test, *.c.test", said("a.test", "b.test", "*.c.test"))
        assertEquals(
            "The certificate is not for a.test: it has no server name among its subject alternative names, and its common name is not used",
            said("a.test"),
        )
        assertEquals("n15.test and 1984 more", said("a.test", *Array(2000) { "n$it.test" }).substringAfterLast(", "))
    }

    /** Whoever made the certificate wrote these: none of them starts a line of the log, and none looks like two names. */
    @Test
    fun aRefusalHasNoCharacterOfANameThatNoNameHas() {
        assertEquals(
            "The certificate is not for a.test: it is for b.test\\u{a}ERROR\\u{20}x, c.test\\u{2c}\\u{20}a.test, \\u{1b}\\u{5b}2J",
            said("a.test", "b.test\nERROR x", "c.test, a.test", "\u001b[2J"),
        )
        assertEquals("a".repeat(253) + "...", said("b.test", "a".repeat(60_000)).substringAfter("it is for "))
    }

    @Test
    fun aPresentedCertificateIsOneLineOfALog() {
        val certificate = PresentedCertificate("CN=a\r\n\u202eERROR", "O=B\u00fccher GmbH")
        assertEquals("CN=a\\u{d}\\u{a}\\u{202e}ERROR issued by O=B\u00fccher GmbH", certificate.description)
        for ((said, by) in listOf(
            "X509 verify error 1: a\\u{a}b" to PlatformVerifyError.X509(1, "a\nb"),
            "OSStatus 1: a\\u{a}b" to PlatformVerifyError.SecTrust(1, "a\nb"),
            "certification path R: a\\u{a}b" to PlatformVerifyError.CertPath("R", "a\nb"),
        )) {
            assertEquals(said, by.description)
            assertEquals("${by::class.simpleName}($said)", by.toString())
        }
        val refused = SystemTrustFailure.Refused(1, "a\nb")
        assertEquals("Refused(a\\u{a}b (CFError 1))", refused.toString())
    }

    private fun said(
        host: String,
        vararg names: String,
    ) = assertIs<ServerNameVerdict.NotCovered>(serverNameVerdict(names.map { CertifiedName.Dns(it) }, host)).said

    private fun addressText(hex: String) =
        if (hex.length == 8) hex.chunked(2).joinToString(".") { it.toInt(16).toString() } else hex.chunked(4).joinToString(":")
}
