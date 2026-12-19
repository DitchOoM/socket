package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.TransportConfig
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * TCP over TLS from the main-like thread. The peer is a JDK [SSLServerSocket] on its own thread (it is
 * test scaffolding, not the API under test). Two shapes: a full round trip with verification off, and
 * a connect with the default, verifying config — which must fail on the self-signed peer, but only
 * after loading the platform trust store, which is the part that must not block. Each is its own test
 * class, so each is the first TLS use in its JVM.
 */
abstract class TlsMainThreadSafetyScenarios(
    private val verifying: Boolean,
) {
    @Test
    fun connectWriteReadClose() =
        LoopbackTlsEchoServer().use { server ->
            runOnMainLike {
                if (verifying) {
                    assertFails {
                        connectTcp(
                            Dial("localhost", server.port),
                            TransportConfig.Default,
                            tls = TlsConfig.Default,
                            options = TcpOptions.Default.withNoDelay(),
                        ) {
                            val socket = this
                            socket.write { writeText("hello") }.getOrElse { error("not written: $it") }
                            socket.read { readString() }.orReturn { error("no reply: $it") }
                        }.orReturn { error("no connection: $it") }
                    }
                    assertOnMainLike("a failed TLS connect")
                } else {
                    connectTcp(
                        Dial("localhost", server.port),
                        TransportConfig.Default,
                        tls = TlsConfig.Insecure,
                        options = TcpOptions.Default.withNoDelay(),
                    ) {
                        val socket = this
                        assertOnMainLike("TLS connect")
                        socket.write { writeText("hello") }.getOrElse { error("not written: $it") }
                        assertEquals("echo:hello", socket.read { readString() }.orReturn { error("no reply: $it") })
                        assertOnMainLike("TLS read")
                    }.orReturn { error("no connection: $it") }
                    assertOnMainLike("TLS close")
                }
            }
        }

    private class LoopbackTlsEchoServer : AutoCloseable {
        private val dir: File = Files.createTempDirectory("main-like-tls").toFile()

        // Loopback, where the clients dial: a wildcard listener can share its port with another process's 127.0.0.1-only one on macOS.
        private val socket =
            serverContext(
                dir,
            ).serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val port: Int = socket.localPort

        init {
            thread(isDaemon = true, name = "loopback-tls-echo") {
                while (!socket.isClosed) {
                    val peer = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching {
                            peer.use {
                                val buffer = ByteArray(5)
                                val n = it.getInputStream().read(buffer)
                                it.getOutputStream().apply {
                                    write("echo:".toByteArray() + buffer.copyOf(n))
                                    flush()
                                }
                                // Hold the connection until the client closes, so the client reads the echo.
                                it.getInputStream().read()
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            socket.close()
            dir.deleteRecursively()
        }

        private companion object {
            const val PASSWORD = "loopback"

            fun serverContext(dir: File): SSLContext {
                val keyStoreFile = File(dir, "server.p12")
                val keytool = File(System.getProperty("java.home"), "bin/keytool").path
                val process =
                    ProcessBuilder(
                        keytool,
                        "-genkeypair",
                        "-alias",
                        "server",
                        "-keyalg",
                        "EC",
                        "-groupname",
                        "secp256r1",
                        "-dname",
                        "CN=localhost",
                        "-validity",
                        "1",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        keyStoreFile.path,
                        "-storepass",
                        PASSWORD,
                        "-keypass",
                        PASSWORD,
                    ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { "keytool failed: $output" }
                val keyStore = KeyStore.getInstance("PKCS12")
                keyStoreFile.inputStream().use { keyStore.load(it, PASSWORD.toCharArray()) }
                val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                keyManagers.init(keyStore, PASSWORD.toCharArray())
                // An explicit (empty) trust-manager list, not null: null would load the platform trust
                // store here, on the test thread, and warm the very cache the client must load itself.
                return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, arrayOf(), null) }
            }
        }
    }
}

class TlsMainThreadSafetyTest : TlsMainThreadSafetyScenarios(verifying = false)

class TlsVerifyingMainThreadSafetyTest : TlsMainThreadSafetyScenarios(verifying = true)
