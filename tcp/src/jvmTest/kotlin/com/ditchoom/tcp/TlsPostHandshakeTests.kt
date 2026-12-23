package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.Provider
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Post-handshake work of the engine is done or ends the connection: what a real engine asks for after its handshake, when the
 * peer sends a handshake message on an open connection. Two engines joined in memory, ours behind [TlsRecords] on either
 * side (the JDK's, and as the client Android's Conscrypt too), the bytes together and one at a time. [NoRepeatEngine] fails a read that asks the engine the same again.
 */
class TlsPostHandshakeTests {
    private enum class Side { Client, Server }

    /** Our records layer on [side] of an open connection, and the engine at the other end. */
    private class Open(
        val ours: SSLEngine,
        val peer: SSLEngine,
        private val engine: NoRepeatEngine = NoRepeatEngine(ours),
    ) {
        private var arriving = ByteBuffer.allocate(0)
        private var chunk = Int.MAX_VALUE
        val sent = ArrayList<ByteArray>()

        val records =
            TlsRecords(
                engine,
                rawRead = { room, _ ->
                    engine.startsAnew()
                    if (!arriving.hasRemaining()) throw TransportException(TransportFailure.Closed.EndOfStream)
                    val into = room.room().byteBuffer
                    val n = minOf(chunk, arriving.remaining(), into.remaining())
                    repeat(n) { into.put(arriving.get()) }
                    n
                },
                rawWrite = { from, _ ->
                    val bytes = ByteArray(from.byteBuffer.remaining()).also { from.byteBuffer.get(it) }
                    sent += bytes
                    bytes.size
                },
                bufferFactory = BufferFactory.managed(),
                plaintexts = plaintextsOf(BufferFactory.managed()),
                ciphertextBytes = RECORD_ROOM,
            )

        fun arrive(
            bytes: ByteArray,
            chunk: Int,
        ) {
            arriving = ByteBuffer.wrap(bytes)
            this.chunk = chunk
        }

        /** What the reads gave until the first failure or end, and it. */
        fun readToTheEnd(): Pair<String, TransportFailure> {
            val text = StringBuilder()
            while (true) {
                engine.startsAnew()
                try {
                    val read = runBlocking { records.unwrap(Duration.INFINITE, Whose.Callers) }
                    check(read.remaining() > 0) { "a clean end though no close_notify came, after \"$text\"" }
                    text.append(read.readText(read.remaining()))
                } catch (e: TransportException) {
                    return text.toString() to assertIs<TransportFailure>(e.failure)
                }
            }
        }

        /** Whether what we sent ends in our close_notify, opened by the peer. */
        fun peerSawTheEnd(): Boolean {
            val wire = ByteBuffer.wrap(sent.fold(ByteArray(0), ByteArray::plus))
            val sink = ByteBuffer.allocate(1 shl 15)
            while (wire.hasRemaining() && !peer.isInboundDone) check(peer.unwrap(wire, sink).bytesConsumed() > 0)
            return peer.isInboundDone
        }

        fun write(text: String) =
            runBlocking {
                records.wrap(BufferFactory.managed().wrap(text.encodeToByteArray()).unwrapFully() as BaseJvmBuffer, Duration.INFINITE)
            }
    }

    private fun open(
        side: Side,
        version: String,
        provider: Provider? = null,
    ): Open {
        val clientContext =
            if (provider != null &&
                side == Side.Client
            ) {
                SSLContext.getInstance("TLS", provider)
            } else {
                SSLContext.getInstance("TLS")
            }
        val client = clientContext.apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
        val server = testServerTlsContext().createSSLEngine()
        client.useClientMode = true
        server.useClientMode = false
        client.enabledProtocols = arrayOf(version)
        handshakeEngines(client, server)
        return if (side == Side.Client) Open(client, server) else Open(server, client)
    }

    private fun everyWay(block: (Side, chunk: Int) -> Unit) {
        for (side in Side.entries) for (chunk in listOf(Int.MAX_VALUE, 1)) block(side, chunk)
    }

    /** The peer's own post-handshake message: a KeyUpdate that asks for ours on TLS 1.3, a renegotiation's first message on 1.2. */
    private fun SSLEngine.beginAgain(): ByteArray {
        beginHandshake()
        return seal(this, "")
    }

    @Test
    fun aRenegotiationEndsTheConnectionAfterWhatCameBefore() =
        everyWay { side, chunk ->
            for ((after, provider) in listOf(
                "" to null,
                "after" to null,
                "" to Conscrypt.newProvider(),
                "after" to Conscrypt.newProvider(),
            )) {
                val open = open(side, "TLSv1.2", provider)
                val before = seal(open.peer, "before")
                val again = open.peer.beginAgain()
                val data = if (after.isEmpty()) ByteArray(0) else seal(open.peer, after)
                open.arrive(before + again + data, chunk)
                val where = "$side, $chunk at a time, then \"$after\", $provider"
                val (text, failure) = open.readToTheEnd()
                assertEquals("before", text, where)
                assertIs<TransportFailure.Tls>(failure, where)
                assertTrue("new handshake" in failure.description, "$where: ${failure.description}")
                assertEquals("" to failure, open.readToTheEnd(), "the read after, $where")
                assertIs<TransportFailure.Tls>(
                    assertIs<TransportException>(runCatching { open.write("more") }.exceptionOrNull(), where).failure,
                    where,
                )
            }
        }

    @Test
    fun aMessageTls13DoesNotHaveAfterTheHandshakeEndsTheConnection() =
        everyWay { side, chunk ->
            for (type in listOf(HELLO_REQUEST, CLIENT_HELLO, SERVER_HELLO, ENCRYPTED_EXTENSIONS, CERTIFICATE, CERTIFICATE_REQUEST)) {
                val open = open(side, "TLSv1.3")
                val before = seal(open.peer, "before")
                val message = open.peer.handshakeMessage(type)
                open.arrive(before + message + seal(open.peer, "after"), chunk)
                val where = "$side, type $type, $chunk at a time"
                val (text, failure) = open.readToTheEnd()
                assertEquals("before", text, where)
                assertIs<TransportFailure.Tls>(failure, where)
                assertEquals("" to failure, open.readToTheEnd(), "the read after, $where")
            }
        }

    @Test
    fun aKeyUpdateIsTakenAndAnsweredWithTheNextWrite() =
        everyWay { side, chunk ->
            for (provider in listOf(null, Conscrypt.newProvider())) {
                val open = open(side, "TLSv1.3", provider)
                open.arrive(seal(open.peer, "before") + open.peer.beginAgain() + seal(open.peer, "after"), chunk)
                val where = "$side, $chunk at a time, $provider"
                val (text, failure) = open.readToTheEnd()
                assertEquals("beforeafter", text, where)
                assertEquals<TransportFailure>(TransportFailure.Closed.EndUnconfirmed, failure, where)
                assertEquals(4, open.write("mine").count, where)
                val opened = ByteBuffer.allocate(1 shl 15)
                val wire = ByteBuffer.wrap(open.sent.reduce(ByteArray::plus))
                while (wire.hasRemaining()) {
                    val result = open.peer.unwrap(wire, opened)
                    assertTrue(result.bytesConsumed() > 0, "$where: $result")
                }
                assertEquals("mine", String(opened.array(), 0, opened.position()), where)
            }
        }

    /** What the peer sent before we end our direction. */
    private enum class Before { Nothing, KeyUpdateUnanswered, NewHandshake, CloseNotify }

    /**
     * Ending our direction (closeWrite) and the goodbye of a close seal close_notify whatever the engine still had to do, and the
     * peer opens it; after a refused handshake a close says no goodbye, and closeWrite still ends.
     */
    @Test
    fun aCloseEndsWhateverTheEngineWasAskedBefore() {
        for (side in Side.entries) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                for (provider in if (side == Side.Client) listOf(null, Conscrypt.newProvider()) else listOf(null)) {
                    for (before in Before.entries) {
                        if (before == Before.KeyUpdateUnanswered && version == "TLSv1.2") continue
                        if (before == Before.NewHandshake && version == "TLSv1.3") continue
                        for (goodbye in listOf(false, true)) closes(side, version, provider, before, goodbye)
                    }
                }
            }
        }
    }

    private fun closes(
        side: Side,
        version: String,
        provider: Provider?,
        before: Before,
        goodbye: Boolean,
    ) {
        val where = "$side $version $provider, $before, goodbye $goodbye"
        val open = open(side, version, provider)
        when (before) {
            Before.Nothing -> Unit
            Before.KeyUpdateUnanswered -> open.arrive(open.peer.beginAgain() + seal(open.peer, "data"), Int.MAX_VALUE)
            Before.NewHandshake -> open.arrive(open.peer.beginAgain(), Int.MAX_VALUE)
            Before.CloseNotify -> {
                open.peer.closeOutbound()
                open.arrive(seal(open.peer, ""), Int.MAX_VALUE)
            }
        }
        // swallowed-cause-ok: the refusal itself is another test's subject; the close after it is this one's
        if (before != Before.Nothing) runBlocking { runCatching { open.records.unwrap(Duration.INFINITE, Whose.Callers) } }
        runBlocking {
            if (goodbye) {
                val outcome = open.records.sayGoodbye()
                val expected = if (before == Before.NewHandshake) GoodbyeOutcome.Cut else GoodbyeOutcome.Sent
                if (outcome != GoodbyeOutcome.AlreadySent) assertEquals(expected, outcome, where)
                if (outcome == GoodbyeOutcome.Cut) return@runBlocking
            } else {
                open.records.sendCloseNotify(Duration.INFINITE)
            }
            if (before != Before.NewHandshake) assertTrue(open.peerSawTheEnd(), where)
        }
    }

    /**
     * [engine] as Android 9 and 10's Conscrypt calls its end: its outbound is done once close_notify is MADE (asked for, or as the
     * answer to the peer's), though a wrap has yet to hand it out, and a close after the peer's end drops what it still holds.
     */
    private class DoneBeforeSentEngine(
        private val engine: SSLEngine,
    ) : NoRepeatEngine(engine) {
        private enum class Notify { NotMade, Held, Dropped }

        private var notify = Notify.NotMade

        private fun made() {
            if (notify != Notify.NotMade) return
            notify = Notify.Held
            engine.closeOutbound()
        }

        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult = super.unwrap(src, dsts, offset, length).also { if (engine.isInboundDone) made() }

        override fun closeOutbound() {
            if (engine.isInboundDone) notify = Notify.Dropped else made()
        }

        override fun isOutboundDone(): Boolean = notify != Notify.NotMade

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult =
            if (notify == Notify.Dropped) {
                SSLEngineResult(SSLEngineResult.Status.CLOSED, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING, 0, 0)
            } else {
                super.wrap(srcs, offset, length, dst)
            }
    }

    /** close_notify is sent when the engine calls its outbound done before handing it out, and is said once. */
    @Test
    fun aCloseNotifyTheEngineStillHoldsIsSent() {
        for (side in Side.entries) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                for (peerEndedFirst in listOf(false, true)) {
                    for (goodbye in listOf(false, true)) {
                        val where = "$side $version, peer ended first $peerEndedFirst, goodbye $goodbye"
                        val real = open(side, version)
                        val open = Open(real.ours, real.peer, DoneBeforeSentEngine(real.ours))
                        if (peerEndedFirst) {
                            open.peer.closeOutbound()
                            open.arrive(seal(open.peer, ""), Int.MAX_VALUE)
                            runBlocking { assertEquals(0, open.records.unwrap(Duration.INFINITE, Whose.Callers).remaining(), where) }
                        }
                        runBlocking {
                            if (goodbye) {
                                assertEquals(GoodbyeOutcome.Sent, open.records.sayGoodbye(), where)
                            } else {
                                open.records.sendCloseNotify(Duration.INFINITE)
                            }
                            assertTrue(open.peerSawTheEnd(), where)
                            val told = open.sent.size
                            assertEquals(GoodbyeOutcome.AlreadySent, open.records.sayGoodbye(), "again, $where")
                            assertEquals(told, open.sent.size, "nothing is sent twice, $where")
                        }
                    }
                }
            }
        }
    }

    /** A record header that names more than a record may hold is no end of the stream. */
    @Test
    fun aRecordOfAnImpossibleSizeIsNoCleanEnd() =
        everyWay { side, chunk ->
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                for (size in listOf(16_641, 16_693, 16_704, 16_705, 18_432, 65_535)) {
                    val open = open(side, version)
                    val record = ByteArray(5 + size)
                    record[0] = 0x17
                    record[1] = 0x03
                    record[2] = 0x03
                    record[3] = (size shr 8).toByte()
                    record[4] = size.toByte()
                    open.arrive(record, if (chunk == 1) 1_000 else chunk)
                    val (text, failure) = open.readToTheEnd()
                    assertEquals("", text)
                    assertIs<TransportFailure.Tls>(failure, "$side, $version, $size")
                }
            }
        }

    /** The same header with exactly the room the engine names (a pooled buffer is larger): refused, not handed over as nothing. */
    @Test
    fun aRecordTheNamedRoomCannotHoldIsRefused() {
        for (side in Side.entries) {
            val engine = open(side, "TLSv1.3").ours
            val record =
                ByteArray(5 + 16_693).also {
                    it[0] = 0x17
                    it[1] = 0x03
                    it[2] = 0x03
                    it[3] = (16_693 shr 8).toByte()
                    it[4] = 16_693.toByte()
                }
            val refused =
                assertFailsWith<TransportException> {
                    TlsEngineSteps(engine).openRecords(ByteBuffer.wrap(record), ByteBuffer.allocate(engine.session.applicationBufferSize))
                }
            assertIs<TransportFailure.Tls>(refused.failure)
        }
    }

    private companion object {
        const val HELLO_REQUEST = 0
        const val CLIENT_HELLO = 1
        const val SERVER_HELLO = 2
        const val ENCRYPTED_EXTENSIONS = 8
        const val CERTIFICATE = 11
        const val CERTIFICATE_REQUEST = 13

        /** A handshake message of [type] with four empty bytes, sealed by this engine's own record layer (tcp/build.gradle.kts opens the package). */
        fun SSLEngine.handshakeMessage(type: Int): ByteArray {
            val context = javaClass.getDeclaredField("conContext").apply { isAccessible = true }.get(this)
            val output =
                context.javaClass
                    .getDeclaredField("outputRecord")
                    .apply { isAccessible = true }
                    .get(context)
            val encode =
                output.javaClass.getDeclaredMethod("encodeHandshake", ByteArray::class.java, Int::class.java, Int::class.java)
            encode.isAccessible = true
            val message = byteArrayOf(type.toByte(), 0, 0, 4, 0, 0, 0, 0)
            encode.invoke(output, message, 0, message.size)
            return seal(this, "")
        }
    }
}
