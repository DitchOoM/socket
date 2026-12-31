@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** An HTTP/1.1 Upgrade tunnel over this library's TLS on loopback: the TLS the tunnel's bytes ride is the library's own on both ends. */
class TunnelOverTlsTests {
    @Test
    fun anUpgradeOverTlsOpensATunnelThatEchoes() =
        runBlocking {
            val config = TransportConfig.Default.leaked()
            connectionScope(config) {
                val owner = this
                val listener =
                    owner
                        .bindTcp(
                            BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                            config = config,
                            tls = TlsServerConfig.of(identity()),
                        ).fold({ it }, { error("$it") })
                val serverSaw = CompletableDeferred<End>()
                val serving =
                    launch {
                        listener.serve {
                            var upgraded = false
                            readEach {
                                val text = readString()
                                if (upgraded) {
                                    this@serve.write { writeText(text) }.let { }
                                } else {
                                    upgraded = true
                                    val head = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"
                                    this@serve.write { writeText(head) }.let { }
                                }
                            }.also { serverSaw.complete(it) }
                        }
                    }
                val scope = CoroutineScope(Job() + Dispatchers.Default)
                withTimeout(30.seconds) {
                    val port = listener.port.number
                    val link = TcpConnection.transport(Dial("127.0.0.1", port), TlsConfig.Insecure, config = config)
                    val tunnels = Http1Tunnels(link, scope)
                    val request = TunnelRequest.Upgrade(Authority("localhost:$port"), RequestTarget("/echo"), ProtocolName.WebSocket)
                    val stream = assertIs<TunnelOpen.Opened>(tunnels.open(request)).stream
                    val sent = stream.write { writeText("hello over tls") }
                    sent.fold({ }, { throw AssertionError("write failed: $it") })
                    val echo = stream.read(atLeast = "hello over tls".length) { readString() }
                    assertEquals("hello over tls", echo.fold({ it }, { throw AssertionError("$it") }))
                    // Our close_notify ends our direction; the server's handler sees it, returns and closes, and the read says so.
                    val half = stream.closeWrite()
                    half.fold({ }, { throw AssertionError("closeWrite failed: $it") })
                    assertEquals(End.PeerFinished, stream.readEach { })
                    // The server's own read ended with our close_notify, not with a bare FIN.
                    assertEquals(End.PeerFinished, serverSaw.await())
                    stream.abort()
                }
                scope.coroutineContext[Job]!!.cancelAndJoin()
                serving.cancelAndJoin()
            }
        }

    internal companion object {
        val store: ByteArray by lazy {
            val dir =
                kotlin.io.path
                    .createTempDirectory("tunnel-tls")
                    .toFile()
            try {
                val file = File(dir, "k.p12")
                val made =
                    ProcessBuilder(
                        listOf(File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "s", "-keyalg", "EC") +
                            listOf("-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1") +
                            listOf("-storetype", "PKCS12", "-storepass", "secret", "-keypass", "secret", "-keystore", file.path),
                    ).redirectErrorStream(true).start()
                val said = made.inputStream.bufferedReader().readText()
                check(made.waitFor() == 0) { said }
                file.readBytes()
            } finally {
                dir.deleteRecursively()
            }
        }

        /** A self-signed certificate for loopback, made by the JDK's `keytool` for this run. */
        fun identity(): TlsIdentity {
            val bytes = BufferFactory.managed().allocate(store.size.bytes)
            bytes.writeBytes(store, 0, store.size)
            bytes.resetForRead()
            return TlsIdentity.Pkcs12(bytes, "secret".toCharArray())
        }
    }
}
