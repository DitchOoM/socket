package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS [TcpConnection.write] reports the PLAINTEXT bytes it consumed from the caller's buffer, as the
 * `ByteSink` contract requires — never the size of the ciphertext it put on the wire. `writeFully`
 * resumes from `position-before-write + count`, so a count that includes the TLS record overhead
 * moves the cursor past the buffer's limit (the write throws) or skips plaintext bytes (the peer
 * receives a corrupted stream).
 *
 * The peer is a JDK [SSLServerSocket] on loopback, so these run without the external TLS harness.
 */
open class JvmTlsWriteTests {
    @Test
    fun writeReportsPlaintextBytesConsumed() =
        runTestNoTimeSkipping {
            val payload = pattern(SMALL_WRITE)
            LoopbackTlsServer(expectedBytes = payload.size).use { server ->
                server.connectClient { socket ->
                    val buffer = payload.toReadBuffer()
                    val written = socket.writeOrThrow(buffer)
                    assertEquals(payload.size, written, "a TLS write must report plaintext bytes, not ciphertext")
                    assertEquals(payload.size, buffer.position())
                }
                assertContentEquals(payload, server.received())
            }
        }

    @Test
    fun sequentialWritesDeliverEveryByteInOrder() =
        runTestNoTimeSkipping {
            val writes = listOf(pattern(SMALL_WRITE), pattern(7), pattern(NOT_A_RECORD_MULTIPLE), pattern(3))
            val expected = writes.fold(ByteArray(0)) { acc, bytes -> acc + bytes }
            LoopbackTlsServer(expectedBytes = expected.size).use { server ->
                server.connectClient { socket ->
                    writes.forEach { socket.writeOrThrow(it.toReadBuffer()) }
                }
                assertContentEquals(expected, server.received())
            }
        }

    @Test
    fun partialWriteResumesFromTheReportedCount() =
        runTestNoTimeSkipping {
            val payload = pattern(NOT_A_RECORD_MULTIPLE)
            LoopbackTlsServer(expectedBytes = payload.size).use { server ->
                server.connectClient { socket ->
                    val buffer = payload.toReadBuffer()
                    val written = socket.writeOrThrow(buffer)
                    assertEquals(buffer.position(), written, "the reported count must equal the cursor advance")
                    socket.writeOrThrow(buffer)
                }
                assertContentEquals(payload, server.received())
            }
        }

    /** Many callers writing on one TLS socket at once: every message arrives whole, each caller's in its order. */
    @Test
    fun concurrentWritersDeliverEveryMessageWholeAndInOrder() =
        runTestNoTimeSkipping {
            val total = WRITERS * MESSAGES * MESSAGE
            LoopbackTlsServer(expectedBytes = total).use { server ->
                server.connectClient { socket ->
                    withContext(Dispatchers.Default) {
                        coroutineScope {
                            repeat(WRITERS) { writer ->
                                launch {
                                    repeat(MESSAGES) { seq ->
                                        socket.writeOrThrow(message(writer, seq).toReadBuffer())
                                    }
                                }
                            }
                        }
                    }
                }
                val next = IntArray(WRITERS)
                server.received().toList().chunked(MESSAGE).forEach { message ->
                    val writer = message[0].toInt()
                    assertEquals(List(MESSAGE - 1) { next[writer].toByte() }, message.drop(1), "writer $writer's message ${next[writer]}")
                    next[writer]++
                }
                assertContentEquals(IntArray(WRITERS) { MESSAGES }, next)
            }
        }

    /** The turn comes after a message: the writer cancelled there has sent whole ones, the last included, and the connection goes on. */
    @Test
    fun aWriterCancelledWhereItGivesItsThreadUpLeavesTheConnectionWhole() =
        runTestNoTimeSkipping {
            val messages = 200
            LoopbackTlsServer(expectedBytes = messages * SMALL_WRITE).use { server ->
                server.connectClient { socket ->
                    val oneThread = Dispatchers.Default.limitedParallelism(1)
                    var whole = 0

                    suspend fun writeOne() {
                        whole++
                        socket.writeOrThrow(pattern(SMALL_WRITE).toReadBuffer())
                    }
                    // Both queued by that thread itself, so the cancel is next in line at the writer's first yield, however slow this machine is.
                    launch(oneThread) {
                        val writer = launch { while (whole < messages) writeOne() }
                        launch { writer.cancel() }
                    }.join()
                    assertTrue(whole in 1 until messages, "the writer kept its thread for all of its $whole messages")
                    assertTrue(socket.life() == TcpConnectionLife.Open, "cut after $whole whole messages")
                    while (whole < messages) writeOne()
                }
                val expected = List(messages) { pattern(SMALL_WRITE) }.reduce(ByteArray::plus)
                assertContentEquals(expected, server.received())
            }
        }

    private class LoopbackTlsServer(
        expectedBytes: Int,
    ) : AutoCloseable {
        private val keyStoreDir: File = Files.createTempDirectory("jvm-tls-write").toFile()
        private val serverSocket: SSLServerSocket =
            serverContext(
                keyStoreDir,
            ).serverSocketFactory.createServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress()) as SSLServerSocket
        private val receivedBytes = CompletableFuture<ByteArray>()
        val port: Int = serverSocket.localPort

        init {
            thread(isDaemon = true, name = "loopback-tls-server") {
                try {
                    serverSocket.accept().use { peer ->
                        receivedBytes.complete(peer.getInputStream().readNBytes(expectedBytes))
                        peer.getOutputStream().apply {
                            write(ACK)
                            flush()
                        }
                    }
                } catch (e: Exception) {
                    receivedBytes.completeExceptionally(e)
                }
            }
        }

        fun received(): ByteArray = receivedBytes.get(10, TimeUnit.SECONDS)

        /**
         * Runs [writes] over a TLS client, then waits for the server's ack before closing: closing with
         * the server's unread bytes still queued makes Windows reset the connection, discarding data the
         * server has not read yet.
         */
        suspend fun connectClient(writes: suspend (TcpConnection) -> Unit) =
            connectTcp(
                Dial(LOOPBACK, port),
                TlsConfig.Insecure,
                config =
                    TransportConfig.Default
                        .leaked(),
            ) {
                val socket = this
                writes(socket)
                val ack = socket.readBuffer(10.seconds)
                assertEquals(ACK.toByte(), ack.readByte())
            }.orReturn { error("no connection: $it") }

        override fun close() {
            serverSocket.close()
            keyStoreDir.deleteRecursively()
        }

        private companion object {
            const val PASSWORD = "loopback"
            const val ACK = 1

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
                        "CN=$LOOPBACK",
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
                return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
            }
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SMALL_WRITE = 5
        const val WRITERS = 8
        const val MESSAGES = 64
        const val MESSAGE = 16

        /** Larger than one 16 KiB TLS record and not a multiple of it. */
        const val NOT_A_RECORD_MULTIPLE = 50_001

        /** The writer's id, then the message's sequence number in every other byte. */
        fun message(
            writer: Int,
            seq: Int,
        ): ByteArray = ByteArray(MESSAGE) { if (it == 0) writer.toByte() else seq.toByte() }

        fun pattern(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

        fun ByteArray.toReadBuffer(): ReadBuffer = BufferFactory.Default.wrap(this)
    }
}
