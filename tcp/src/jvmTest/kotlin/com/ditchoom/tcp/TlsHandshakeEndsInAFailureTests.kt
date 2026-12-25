@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.Provider
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A handshake that cannot succeed is told as a typed TLS failure, at once: not as a cancellation nobody asked for, and not after a wait
 * on a peer that has nothing more to say. In memory; a read of the peer past what the row sends is that wait, and fails the test.
 */
class TlsHandshakeEndsInAFailureTests {
    private class WaitedForThePeer : AssertionError("the handshake waited for a peer that has nothing more to say")

    /** What a handshake came to: what its caller is told, and each write it made. */
    private class Ended(
        val thrown: Throwable,
        val wire: List<ByteArray>,
    )

    /** A handshake as [side] that is sent [flights], one a read, and then nothing. */
    private fun handshakeSent(
        vararg flights: ByteArray,
        side: TlsSide = client,
        engineFor: (SSLEngine) -> SSLEngine = { it },
    ): Ended {
        val left = ArrayDeque(flights.toList())
        val wire = ArrayList<ByteArray>()
        val factory = BufferFactory.managed()
        val handler =
            JvmTlsHandler(
                config = TlsConfig.Insecure,
                side = side,
                rawRead = { room, _ ->
                    val flight = left.removeFirstOrNull() ?: throw WaitedForThePeer()
                    room.room().byteBuffer.put(flight)
                    flight.size
                },
                rawWrite = { from, _ ->
                    val bytes = ByteArray(from.byteBuffer.remaining()).also { from.byteBuffer.get(it) }
                    wire += bytes
                    bytes.size
                },
                bufferFactory = factory,
                plaintexts = plaintextsOf(factory),
                ciphertextBytes = RECORD_ROOM,
                engineFor = engineFor,
                clock = HandClock(),
                answerWithin = Duration.INFINITE,
            )
        val thrown = runBlocking { withTimeout(20.seconds) { runCatching { handler.handshake(Duration.INFINITE) }.exceptionOrNull() } }
        return Ended(thrown ?: throw AssertionError("the handshake did not fail"), wire)
    }

    /**
     * What Conscrypt of Android 10 does with a ServerHello it refuses, seen on API 29: the unwrap answers OK and asks to send, the wrap hands the
     * alert out and answers OK, the status is NEED_UNWRAP, and only the call after that throws.
     */
    private class KeepsItsFailure(
        engine: SSLEngine,
    ) : NoRepeatEngine(engine) {
        private enum class At { Shaking, AlertHeld, AlertOut }

        private var at = At.Shaking
        private val failure = SSLHandshakeException("UNSUPPORTED_PROTOCOL")

        override fun getHandshakeStatus(): HandshakeStatus =
            when (at) {
                At.Shaking -> super.getHandshakeStatus()
                At.AlertHeld -> HandshakeStatus.NEED_WRAP
                At.AlertOut -> HandshakeStatus.NEED_UNWRAP
            }

        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult {
            if (at == At.AlertOut) throw failure
            if (!src.hasRemaining()) return super.unwrap(src, dsts, offset, length)
            val took = src.remaining()
            src.position(src.limit())
            at = At.AlertHeld
            return SSLEngineResult(Status.OK, HandshakeStatus.NEED_WRAP, took, 0)
        }

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult =
            when (at) {
                At.Shaking -> super.wrap(srcs, offset, length, dst)
                At.AlertHeld -> {
                    dst.put(PROTOCOL_VERSION)
                    at = At.AlertOut
                    SSLEngineResult(Status.OK, HandshakeStatus.NEED_UNWRAP, 0, PROTOCOL_VERSION.size)
                }
                At.AlertOut -> throw failure
            }
    }

    @Test
    fun anEngineThatKeepsItsFailureIsAskedBeforeThePeerIsWaitedFor() {
        val ended = handshakeSent(byteArrayOf(22, 3, 1, 0, 1, 2), engineFor = ::KeepsItsFailure)
        assertIs<TransportFailure.Tls>(assertIs<TransportException>(ended.thrown, "${ended.thrown}").failure)
        assertTrue("UNSUPPORTED_PROTOCOL" in ended.thrown.message.orEmpty(), "${ended.thrown}")
        assertContentEquals(PROTOCOL_VERSION, ended.wire.last(), "the alert left, once")
        assertEquals(2, ended.wire.size, "the hello and the alert")
    }

    /** An engine whose first call after the hello does [breaks], as a trust manager of the app's called from inside it may. */
    private class Breaks(
        engine: SSLEngine,
        private val breaks: () -> Nothing,
    ) : NoRepeatEngine(engine) {
        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult = if (src.hasRemaining()) breaks() else super.unwrap(src, dsts, offset, length)
    }

    /** An engine with a task that does [breaks]. */
    private class BreaksInATask(
        engine: SSLEngine,
        private val breaks: () -> Nothing,
    ) : NoRepeatEngine(engine) {
        override fun getHandshakeStatus(): HandshakeStatus = HandshakeStatus.NEED_TASK

        override fun getDelegatedTask(): Runnable = Runnable { breaks() }
    }

    /** The caller goes on, so whatever cancellation comes from inside is a failure. An interrupted call is one too: a blocking call turns it into a cancel. */
    @Test
    fun noHandshakeEndsAsACancelNobodyAskedFor() {
        val breaks =
            mapOf<String, () -> Nothing>(
                "a cancellation" to { throw CancellationException("a trust check of the app's gave up") },
                "an interrupt" to { throw InterruptedException("a trust check of the app's was interrupted") },
            )
        for ((what, breaking) in breaks) {
            val places =
                mapOf<String, (SSLEngine) -> SSLEngine>(
                    "making the engine" to { _ -> breaking() },
                    "a call of the engine" to { Breaks(it, breaking) },
                    "a task of the engine" to { BreaksInATask(it, breaking) },
                )
            for ((where, engineFor) in places) {
                // Nothing turns an interrupt that comes from making the engine into a cancel: it is told as it is.
                if (where == "making the engine" && what == "an interrupt") continue
                val thrown = handshakeSent(byteArrayOf(22, 3, 3, 0, 1, 2), engineFor = engineFor).thrown
                assertIs<TransportFailure.Tls>(assertIs<TransportException>(thrown, "$what in $where: $thrown").failure, "$what in $where")
            }
        }
    }

    /** The first five bytes of a handshake record of 2^14 + 2049 bytes: one more than any record may have. */
    private val tooLong = byteArrayOf(22, 3, 3, 0x48, 1)

    private fun over(provider: Provider?): (SSLEngine) -> SSLEngine =
        { made -> if (provider == null) made else clientEngineOf(provider).apply { useClientMode = made.useClientMode } }

    /** RFC 8446 section 5.2: record_overflow, by either side, with either engine, before a byte of the record's body came. */
    @Test
    fun aFirstRecordLongerThanAnyMayBeIsRefusedByItsHeader() {
        for ((name, provider) in listOf("JDK" to null, "Conscrypt" to Conscrypt.newProvider())) {
            for (side in listOf(client, server)) {
                val where = "$name ${side::class.simpleName}"
                val ended = handshakeSent(tooLong, side = side, engineFor = over(provider))
                assertIs<TransportFailure.Tls>(assertIs<TransportException>(ended.thrown, "$where: ${ended.thrown}").failure, where)
                assertContentEquals(RECORD_OVERFLOW, ended.wire.last(), where)
                assertEquals(if (side === server) 1 else 2, ended.wire.size, "$where: nothing but its hello went before the alert")
            }
        }
    }

    /** Once the server's hello was opened an alert goes out sealed, and no engine seals one it did not make: the refusal is told, nothing false is sent. */
    @Test
    fun aLaterRecordLongerThanAnyMayBeIsRefusedWithoutAnAlertInTheClear() {
        val hello = byteArrayOf(22, 3, 3, 0, 1, 2)
        val ended = handshakeSent(hello + tooLong, engineFor = { TakesTheHello(it, hello.size) })
        assertIs<TransportFailure.Tls>(assertIs<TransportException>(ended.thrown, "${ended.thrown}").failure)
        assertEquals(1, ended.wire.size, "the hello alone")
    }

    /** An engine that takes the server's hello, [size] bytes, and waits for more. */
    private class TakesTheHello(
        engine: SSLEngine,
        private val size: Int,
    ) : NoRepeatEngine(engine) {
        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult {
            if (src.remaining() <= size) return SSLEngineResult(Status.BUFFER_UNDERFLOW, HandshakeStatus.NEED_UNWRAP, 0, 0)
            src.position(src.position() + size)
            return SSLEngineResult(Status.OK, HandshakeStatus.NEED_UNWRAP, size, 0)
        }
    }

    /**
     * On an open connection too: what came before it is read, and the next read fails without a wait for the rest. JSSE refuses it by itself,
     * and its alert goes out; Conscrypt would wait, and makes none.
     */
    @Test
    fun aRecordLongerThanAnyMayBeEndsAnOpenConnectionByItsHeader() =
        runBlocking {
            for ((name, provider) in listOf("JDK" to null, "Conscrypt" to Conscrypt.newProvider())) {
                withTimeout(20.seconds) {
                    val pair = InMemoryTlsPair(engineFor = over(provider))
                    pair.handshake()
                    pair.deliver(pair.serverRecord("before") + byteArrayOf(23, 3, 3, 0x48, 1))
                    assertEquals("before", pair.clientReads(), name)
                    val refused = if (provider == null) "Input record too big" else "A TLS record larger than TLS allows"
                    repeat(2) { assertTrue(refused in pair.clientReads(), name) }
                    if (provider == null) {
                        val alert = assertIs<ServerSaw.Failed>(pair.serverReads(untilBytes = 1)).failure
                        assertTrue("alert" in alert, alert)
                    } else {
                        assertEquals(0, pair.leftOnTheWire(), name)
                    }
                }
            }
        }

    private companion object {
        val client = TlsSide.Client(Host("names.test"), Port(443))
        val server = TlsSide.Server(TlsServerContexts.of(TlsServerConfig.of(testServerIdentity())))
        val PROTOCOL_VERSION = alertRecord(2, 70)
        val RECORD_OVERFLOW = alertRecord(2, 22)
    }
}
