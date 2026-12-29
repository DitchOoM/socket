@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.tls.TlsVersion
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rmdir
import kotlin.random.Random

internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer = startSessionTlsServer(version)

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit) {
    val trust = TestTrust()
    try {
        block(TestClients { EpollTcpClientConnection(it, NetworkBinding.DefaultRoute, trust.contexts) })
    } finally {
        trust.close()
    }
}

/** A trust of its own: a CA file holding [AlpnTestCertificate] alone, and an empty hashed directory. */
internal class TestTrust {
    private val directory = "/tmp/tls-trust-${getpid()}-${Random.nextLong().toULong()}"
    private val file = "$directory/ca.pem"
    private val hashed = "$directory/certs"
    val contexts = LinuxTlsContexts(listOf(CaLocation(file, hashed)))

    init {
        check(mkdir(directory, 0x1C0u) == 0 && mkdir(hashed, 0x1C0u) == 0) { "cannot make $directory" }
        replaceCaFile(AlpnTestCertificate.CERT_PEM)
    }

    fun replaceCaFile(pem: String) {
        writeFile("$file.new", pem + "\n")
        check(rename("$file.new", file) == 0)
    }

    suspend fun handshakeWith(
        port: Int,
        host: String = "localhost",
        tls: TlsConfig = TlsConfig.Default,
    ): HandshakeSeen = EpollTcpClientConnection(anyNameIsLoopback(tls), NetworkBinding.DefaultRoute, contexts).handshakeAs(host, port)

    fun close() {
        remove(file)
        rmdir(hashed)
        rmdir(directory)
    }
}
