package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.qlogsWritten
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core connection writes quiche's qlog where its capture names one, and a server's connections where the
 * `QUIC_QLOG_DIR` door names one; each file is JSON-SEQ (RFC 7464) whose every record parses as JSON, a header first.
 */
class CoreQlogTests {
    @Test
    fun aCoreClientAndItsCoreServerEachWriteAQlogAQlogParserAccepts() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreQlogTests::class) {
                val dir = Files.createTempDirectory("core-qlog").toFile()
                val clientQlog = File(dir, "client.sqlog")
                val serverDir = File(dir, "server").apply { mkdirs() }
                val capture =
                    QuicTraceCapture.minting({
                        QuicConnectionCapture(sink = TraceSink { }, qlog = QlogTarget.File(pathOf(clientQlog.absolutePath)))
                    }, QlogDeclaration.NotBudgeted)
                val accepted = CompletableDeferred<CoreConnection>()
                withQlogDir(serverDir) {
                    withCoreEchoServer(realClock, onAccepted = { accepted.complete(it) }) { server ->
                        val client =
                            connectCore(
                                realClock,
                                server.port,
                                options = coreTestOptions.withTrace(Tracing.Captured(capture)),
                                loops = realClock.loops,
                            )
                        val stream = client.connection.openStream()
                        val payload = BufferPool.io.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(7) } }
                        payload.resetForRead()
                        stream.writeAvailable(payload, 10.seconds)
                        payload.freeIfNeeded()
                        val back = stream.read(10.seconds)
                        val backBytes = back.bufferOrNull() ?: fail("no echo: $back")
                        backBytes.freeIfNeeded()
                        client.connection.close(QuicError.NoError)
                        freed(client.connection)
                    }
                }
                freed(accepted.await())

                assertQlog(clientQlog, "client")
                val serverQlogs = serverDir.listFiles { f -> f.name.endsWith(".sqlog") }.orEmpty()
                assertEquals(1, serverQlogs.size, "one qlog for the server's one connection: ${serverQlogs.map { it.name }}")
                assertTrue(serverQlogs[0].name.startsWith("quiche-server-"), serverQlogs[0].name)
                assertQlog(serverQlogs[0], "server")
            }
        }

    /**
     * The interop server is stopped by the runner while connections are live, and the process may end before a connection
     * is freed (a stop that came too soon, a kill). A qlog written through a buffer that empties when it is full or when the
     * connection is freed is cut off mid-record then, and the gate knows nothing of what we did ("our qlog is truncated").
     * What a live connection logged reaches its file while it is live, in whole records.
     */
    @Test
    fun aLiveConnectionsQlogIsWholeOnDiskBeforeItIsFreed() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreQlogTests::class) {
                val dir = Files.createTempDirectory("core-qlog-live").toFile()
                val serverDir = File(dir, "server").apply { mkdirs() }
                withQlogDir(serverDir) {
                    withCoreEchoServer(realClock) { server ->
                        val client = connectCore(realClock, server.port, options = coreTestOptions, loops = realClock.loops)
                        val stream = client.connection.openStream()
                        val payload = BufferPool.io.allocate(PAYLOAD.bytes).apply { repeat(PAYLOAD) { writeByte(7) } }
                        payload.resetForRead()
                        stream.writeAvailable(payload, 10.seconds)
                        payload.freeIfNeeded()
                        val back = stream.read(10.seconds)
                        back.bufferOrNull()?.freeIfNeeded() ?: fail("no echo: $back")
                        // The echo came back: the server logged the packets it received and sent for it, and is still open.
                        val serverQlogs =
                            serverDir
                                .listFiles { f -> f.name.startsWith("quiche-server-") && f.name.endsWith(".sqlog") }
                                .orEmpty()
                        assertEquals(1, serverQlogs.size, "one qlog for the server's one connection: ${serverQlogs.map { it.name }}")
                        assertQlog(serverQlogs[0], "server")
                        client.connection.close(QuicError.NoError)
                        freed(client.connection)
                    }
                }
            }
        }

    /**
     * The interop client's shape: a connection's block returns and the caller goes on (the client then exits the
     * process). The client's socket close is held until the caller has read the qlog, so a close that returned before
     * the connection was freed on its loop reads a qlog that never gets the close.
     */
    @Test
    fun aBlockThatReturnedHasItsQlogWholeWithTheCloseWeSent() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreQlogTests::class) {
                val dir = Files.createTempDirectory("core-qlog-release").toFile()
                val clientQlog = File(dir, "client.sqlog")
                val capture =
                    QuicTraceCapture.minting({
                        QuicConnectionCapture(sink = TraceSink { }, qlog = QlogTarget.File(pathOf(clientQlog.absolutePath)))
                    }, QlogDeclaration.NotBudgeted)
                val read = CountDownLatch(1)
                withCoreEchoServer(realClock) { server ->
                    val client =
                        connectCore(
                            realClock,
                            server.port,
                            options = coreTestOptions.withTrace(Tracing.Captured(capture)),
                            wrapIo = { CloseAfter(it, read) },
                            loops = realClock.loops,
                        )
                    try {
                        client.connection.public().asBlock { }
                        assertQlog(clientQlog, "client") { PACKET_SENT in it && CONNECTION_CLOSE in it }
                    } finally {
                        read.countDown()
                    }
                }
            }
        }

    /**
     * The interop client's other shape: a connect whose handshake the server ended raises, the connection lingers in
     * its draining period, and the client exits the process. Stopping the client's loops before the exit frees it; the
     * socket's close is held as above, so a stop that returned before the connection was freed leaves a qlog without the
     * server's CONNECTION_CLOSE.
     */
    @Test
    fun aConnectThePeerEndedHasItsQlogWholeOnceItsLoopsStopped() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreQlogTests::class) {
                val dir = Files.createTempDirectory("core-qlog-failed-connect").toFile()
                val clientQlog = File(dir, "client.sqlog")
                val capture =
                    QuicTraceCapture.minting({
                        QuicConnectionCapture(sink = TraceSink { }, qlog = QlogTarget.File(pathOf(clientQlog.absolutePath)))
                    }, QlogDeclaration.NotBudgeted)
                val read = CountDownLatch(1)
                val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                withCoreEchoServer(realClock) { server ->
                    try {
                        val failed =
                            runCatching {
                                connectCore(
                                    realClock,
                                    server.port,
                                    loops = loops,
                                    options =
                                        coreTestOptions
                                            .withApplicationProtocols(listOf(UNSERVED_ALPN))
                                            .withTrace(Tracing.Captured(capture)),
                                    wrapIo = { CloseAfter(it, read) },
                                )
                            }.exceptionOrNull()
                        assertTrue(failed is QuicCloseException, "the server refuses an unserved ALPN: $failed")
                        loops.closeAndJoin()
                        assertQlog(clientQlog, "client") { PACKET_RECEIVED in it && CONNECTION_CLOSE in it }
                    } finally {
                        read.countDown()
                        loops.close()
                    }
                }
            }
        }

    /** Holds the socket's close until [read] opens, or [HOLD_SECONDS] passed. */
    private class CloseAfter(
        private val inner: DatagramBatchIo,
        private val read: CountDownLatch,
    ) : DatagramBatchIo by inner {
        override fun close(): SocketClosed {
            holdingALoopOnPurpose("the socket's close is held on the loop to prove a stop waits for the connection to be freed") {
                read.await(HOLD_SECONDS, TimeUnit.SECONDS)
            }
            return inner.close()
        }
    }

    /** The connection's scope ends once quiche freed it and logs no more. */
    private suspend fun freed(connection: CoreConnection) = withTimeout(10.seconds) { connection.coroutineContext.job.join() }

    /** [file] as it is once all that was logged before this call is in it: read once. */
    private fun assertQlog(
        file: File,
        vantage: String,
        holds: (String) -> Boolean = { true },
    ) {
        qlogsWritten()
        assertTrue(file.length() > 0, "$file was not written")
        val records =
            file
                .readText()
                .split(RECORD_SEPARATOR)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        assertTrue(records.size > 2, "$file holds a header and events: ${records.size} records")
        records.forEachIndexed { index, record -> JsonCheck(record).document("$file record $index") }
        val header = records.first()
        assertTrue("\"serialization_format\":\"JSON-SEQ\"" in header, "$file header: $header")
        assertTrue(
            "\"vantage_point\":{\"type\":\"$vantage\"" in header.replace(" ", ""),
            "$file header names the $vantage vantage: $header",
        )
        val events = records.drop(1)
        assertTrue(events.any { "\"name\":\"quic:packet_sent\"" in it }, "$file has sent packets")
        assertTrue(events.any { "\"name\":\"quic:packet_received\"" in it }, "$file has received packets")
        assertTrue(file.readText().endsWith("\n"), "$file ends mid-record")
        assertTrue(events.any(holds), "$file holds the record looked for")
    }

    /** The JVM's `QUIC_QLOG_DIR` seam: a process cannot set its own environment, the property is read first. */
    private inline fun <T> withQlogDir(
        dir: File,
        block: () -> T,
    ): T {
        val previous = System.getProperty(QLOG_DIR_PROPERTY)
        System.setProperty(QLOG_DIR_PROPERTY, dir.absolutePath)
        try {
            return block()
        } finally {
            if (previous == null) System.clearProperty(QLOG_DIR_PROPERTY) else System.setProperty(QLOG_DIR_PROPERTY, previous)
        }
    }

    private companion object {
        const val PAYLOAD = 64
        const val RECORD_SEPARATOR = '\u001e'
        const val QLOG_DIR_PROPERTY = "quic.qlog.dir"

        /** The longest a held socket close waits: a close that waits for the release meets it every run. */
        const val HOLD_SECONDS = 1L
        const val PACKET_SENT = "\"name\":\"quic:packet_sent\""
        const val PACKET_RECEIVED = "\"name\":\"quic:packet_received\""
        val UNSERVED_ALPN = ApplicationProtocol("not-served")
        const val CONNECTION_CLOSE = "\"frame_type\":\"connection_close\""
    }
}

/** A strict RFC 8259 recognizer: [document] fails unless the whole text is exactly one JSON value. */
private class JsonCheck(
    private val text: String,
) {
    private var at = 0

    fun document(name: String) {
        try {
            value()
            space()
            if (at != text.length) bad("trailing text")
        } catch (e: IllegalArgumentException) {
            fail("$name is not JSON: ${e.message} at $at in ${text.take(200)}")
        }
    }

    private fun value() {
        space()
        when (peek()) {
            '{' -> obj()
            '[' -> array()
            '"' -> string()
            't' -> word("true")
            'f' -> word("false")
            'n' -> word("null")
            else -> number()
        }
    }

    private fun obj() {
        at++
        space()
        if (peek() == '}') return run { at++ }
        while (true) {
            space()
            string()
            space()
            expect(':')
            value()
            space()
            when (next()) {
                ',' -> continue
                '}' -> return
                else -> bad("expected , or }")
            }
        }
    }

    private fun array() {
        at++
        space()
        if (peek() == ']') return run { at++ }
        while (true) {
            value()
            space()
            when (next()) {
                ',' -> continue
                ']' -> return
                else -> bad("expected , or ]")
            }
        }
    }

    private fun string() {
        expect('"')
        while (true) {
            val c = next()
            when {
                c == '"' -> return
                c == '\\' -> if (next() == 'u') repeat(4) { if (!next().isLetterOrDigit()) bad("bad \\u escape") }
                c < ' ' -> bad("control character in a string")
            }
        }
    }

    private fun number() {
        val start = at
        if (peek() == '-') at++
        while (at < text.length && (text[at].isDigit() || text[at] in ".eE+-")) at++
        if (at == start || text.substring(start, at).toDoubleOrNull() == null) bad("not a value")
    }

    private fun word(w: String) {
        if (!text.startsWith(w, at)) bad("expected $w")
        at += w.length
    }

    private fun expect(c: Char) {
        if (next() != c) bad("expected $c")
    }

    private fun space() {
        while (at < text.length && text[at] in " \t\r\n") at++
    }

    private fun peek(): Char = if (at < text.length) text[at] else bad("unexpected end")

    private fun next(): Char = peek().also { at++ }

    private fun bad(why: String): Nothing = throw IllegalArgumentException(why)
}
