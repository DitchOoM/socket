package com.ditchoom.tcp

import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsVersion
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory

internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer = startSessionTlsServer(version)

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit) =
    trusting(AlpnTestCertificate.CERT_PEM) { block(TestClients { TcpConnection.allocate(it) }) }

/** Runs [block] with the system trust store holding [pem] alone (`javax.net.ssl.trustStore`). */
internal suspend fun trusting(
    pem: String,
    block: suspend () -> Unit,
) {
    if (skippedOnArt(TestCertificateTrust::class, "ART ignores javax.net.ssl.trustStore and TlsConfig has no trust anchors")) return
    val file = File.createTempFile("test-trust", ".p12")
    val keys = listOf("javax.net.ssl.trustStore" to file.path, "javax.net.ssl.trustStorePassword" to "changeit")
    val before = keys.map { (key, _) -> key to System.getProperty(key) }
    val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
    store.setCertificateEntry("test", CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()))
    file.outputStream().use { store.store(it, "changeit".toCharArray()) }
    keys.forEach { (key, value) -> System.setProperty(key, value) }
    try {
        block()
    } finally {
        before.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
        file.delete()
    }
}

/** The site named in the skip of [trusting]. */
private object TestCertificateTrust
