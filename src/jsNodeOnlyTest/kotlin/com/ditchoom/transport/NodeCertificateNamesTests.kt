@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** [ServerNamesTable] through Node's own text of a certificate's names. */
class NodeCertificateNamesTests {
    @Test
    fun everyRowOfTheTableHoldsForACertificate() {
        for (row in ServerNamesTable.rows) assertEquals(row.covered, covers(row.host, row.names, row.commonName), "$row".take(200))
    }

    @Test
    fun aMappedAddressIsItself() {
        assertEquals(false, covers("192.0.2.1", listOf(ServerNamesTable.mapped)))
        assertEquals(true, covers("::ffff:192.0.2.1", listOf(ServerNamesTable.mapped)))
    }

    @Test
    fun aListThatBreaksItsOwnRuleHasNoName() {
        assertEquals(listOf("a.test", "b.test"), certifiedNames("DNS:a.test, URI:x, DNS:\"b.test\"").map { it.text })
        for (text in listOf(
            "DNS:a.test,DNS:b.test",
            "DNS:a.test, b.test",
            "DNS:\"a.test",
            "DNS:\"a.test\"b",
            "DNS:a\"b, DNS:a.test",
            "a.test",
        )) {
            assertEquals(emptyList(), certifiedNames(text), text)
        }
    }

    @Test
    fun aRefusalIsTypedAsANameMismatch() {
        val refused = assertFailsWith<TransportException> { requireCertificateNames("DNS:b.test", "a.test") }
        val why = assertIs<TransportFailure.Tls.ServerCertificateRejected>(refused.failure).rejection
        assertEquals(ChainFault.NameMismatch, assertIs<PeerCertificateRejection.ChainNotVerified>(why).verdict.fault)
    }

    private fun covers(
        host: String,
        names: List<San>,
        commonName: String = "unused.example",
    ): Boolean {
        val der = nodeModule("buffer").Buffer.from(ServerNamesTable.certificateOf(names, commonName).toTypedArray())
        val certificate = newCertificate(nodeModule("crypto").X509Certificate, der)
        return try {
            requireCertificateNames((certificate.toLegacyObject().subjectaltname as? String).orEmpty(), Host(host).certificateHost)
            true
        } catch (_: TransportException) {
            false
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun newCertificate(
        type: dynamic,
        der: dynamic,
    ): dynamic = js("new type(der)")
}
