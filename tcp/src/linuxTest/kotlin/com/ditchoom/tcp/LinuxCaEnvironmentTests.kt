@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.setenv
import platform.posix.unsetenv
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The Linux client's default trust honours `SSL_CERT_FILE` as the openssl CLI, libcurl and Python do: a bundle holding only a
 * test CA accepts that CA's leaf, and the contexts made without the variable refuse it.
 */
class LinuxCaEnvironmentTests {
    @Test
    fun theFileSslCertFileNamesIsTheDefaultTrust() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val directory = "/tmp/tls-env-${getpid()}-${Random.nextLong().toULong()}"
            check(mkdir(directory, 0x1C0u) == 0) { "cannot make $directory" }
            val bundle = "$directory/bundle.pem"
            writeFile(bundle, AlpnTestCertificate.CERT_PEM + "\n")
            val server = startSessionTlsServer(TlsVersion.Tls13)
            val before = getenv("SSL_CERT_FILE")?.toKString()
            try {
                unsetenv("SSL_CERT_FILE")
                val without = LinuxTlsContexts()
                assertFailsWithFailure<TransportFailure.Tls> {
                    EpollTcpClientConnection(
                        anyNameIsLoopback(TlsConfig.Default),
                        NetworkBinding.DefaultRoute,
                        without,
                    ).handshakeAs("localhost", server.port)
                }
                check(setenv("SSL_CERT_FILE", bundle, 1) == 0)
                val with = LinuxTlsContexts()
                val seen =
                    EpollTcpClientConnection(
                        anyNameIsLoopback(TlsConfig.Default),
                        NetworkBinding.DefaultRoute,
                        with,
                    ).handshakeAs("localhost", server.port)
                assertEquals(HandshakeSeen.Full, seen)
            } finally {
                if (before == null) unsetenv("SSL_CERT_FILE") else setenv("SSL_CERT_FILE", before, 1)
                server.close()
                remove(bundle)
                rmdir(directory)
            }
        }
}
