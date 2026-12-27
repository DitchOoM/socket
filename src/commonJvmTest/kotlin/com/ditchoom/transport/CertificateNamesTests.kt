package com.ditchoom.transport

import com.ditchoom.address.Host
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** [ServerNamesTable] through the platform's own reader of a certificate. */
class CertificateNamesTests {
    @Test
    fun everyRowOfTheTableHoldsForACertificate() {
        for (row in ServerNamesTable.rows) assertEquals(row.covered, covers(row.host, row.names, row.commonName), "$row".take(200))
    }

    /** The JDK gives an IPv4-mapped address as the IPv4 address. */
    @Test
    fun aMappedAddressIsTheIpv4AddressTheReaderMakesOfIt() {
        assertEquals(true, covers("192.0.2.1", listOf(ServerNamesTable.mapped)))
        assertEquals(false, covers("::ffff:192.0.2.1", listOf(ServerNamesTable.mapped)))
    }

    @Test
    fun aNameTheReaderDoesNotGiveIsNone() {
        assertEquals(emptyList(), certifiedNames(listOf(listOf(1, "a.test"), listOf(6, "a.test"), listOf(2), emptyList<Any>())))
    }

    @Test
    fun aRefusalIsTypedAsANameMismatch() {
        val refused = assertFailsWith<CertificateException> { requireCertificateNames(certificate(listOf(San.Dns("b.test"))), "a.test") }
        assertEquals(ChainFault.NameMismatch, chainVerdictOf(refused).fault)
    }

    private fun covers(
        host: String,
        names: List<San>,
        commonName: String = "unused.example",
    ): Boolean =
        try {
            requireCertificateNames(certificate(names, commonName), Host(host).certificateHost)
            true
        } catch (_: CertificateException) {
            false
        }

    private fun certificate(
        names: List<San>,
        commonName: String = "unused.example",
    ): X509Certificate =
        ServerNamesTable.certificateOf(names, commonName).toByteArray().inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
}
