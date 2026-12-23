package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration

/**
 * A call of the engine that moved nothing is never repeated as it was, whatever the engine then asks for: in a read, a write, a
 * close and each step of the handshake. The engine is a stub that answers what the row says; [NoRepeatEngine] fails a repeat.
 */
class TlsEngineProgressTests {
    /** An open connection's engine that takes the first [takes] bytes and then nothing, always asking for [asks]. */
    private class Stalled(
        private val asks: HandshakeStatus,
        private var takes: Int = 0,
        private val delegate: SSLEngine = SSLContext.getDefault().createSSLEngine(),
    ) : SSLEngine() {
        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ) = SSLEngineResult(Status.OK, asks, 0, 0)

        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult {
            val took = minOf(takes, src.remaining())
            takes -= took
            src.position(src.position() + took)
            return SSLEngineResult(Status.OK, asks, took, 0)
        }

        override fun getDelegatedTask(): Runnable? = null

        override fun getHandshakeStatus(): HandshakeStatus = asks

        override fun beginHandshake() = Unit

        override fun closeInbound() = Unit

        override fun isInboundDone(): Boolean = false

        override fun closeOutbound() = Unit

        override fun isOutboundDone(): Boolean = false

        override fun getSession() = delegate.session

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun getEnabledCipherSuites(): Array<String> = emptyArray()

        override fun setEnabledCipherSuites(suites: Array<out String>) = Unit

        override fun getSupportedProtocols(): Array<String> = emptyArray()

        override fun getEnabledProtocols(): Array<String> = emptyArray()

        override fun setEnabledProtocols(protocols: Array<out String>) = Unit

        override fun setUseClientMode(mode: Boolean) = Unit

        override fun getUseClientMode(): Boolean = true

        override fun setNeedClientAuth(need: Boolean) = Unit

        override fun getNeedClientAuth(): Boolean = false

        override fun setWantClientAuth(want: Boolean) = Unit

        override fun getWantClientAuth(): Boolean = false

        override fun setEnableSessionCreation(flag: Boolean) = Unit

        override fun getEnableSessionCreation(): Boolean = false
    }

    private fun recordsOver(engine: SSLEngine): TlsRecords {
        val checked = NoRepeatEngine(engine)
        return TlsRecords(
            checked,
            rawRead = { room, _ ->
                checked.startsAnew()
                room.room().byteBuffer.put(ByteArray(ARRIVED))
                ARRIVED
            },
            rawWrite = { _, _ -> error("the engine sealed nothing") },
            bufferFactory = BufferFactory.managed(),
            plaintexts = plaintextsOf(BufferFactory.managed()),
            ciphertextBytes = RECORD_ROOM,
        )
    }

    @Test
    fun aReadWhoseEngineTakesNothingFailsForGood() {
        for (asks in HandshakeStatus.entries) {
            for (takes in listOf(0, ARRIVED - 1)) {
                runBlocking {
                    val records = recordsOver(Stalled(asks, takes))
                    val first = assertFailsWithTls("$asks after $takes bytes") { records.unwrap(Duration.INFINITE, Whose.Librarys) }
                    assertSame(first, assertFailsWithTls("again") { records.unwrap(Duration.INFINITE, Whose.Callers) })
                }
            }
        }
    }

    @Test
    fun aWriteWhoseEngineSealsNothingFails() {
        for (asks in HandshakeStatus.entries) {
            runBlocking {
                val plain = BufferFactory.managed().wrap(ByteArray(3)).unwrapFully() as BaseJvmBuffer
                assertFailsWithTls("$asks") { recordsOver(Stalled(asks)).wrap(plain, Duration.INFINITE) }
            }
        }
    }

    @Test
    fun aCloseNotifyTheEngineDoesNotSealIsNotCalledSent() =
        runBlocking {
            assertFailsWithTls("closeWrite") { recordsOver(Stalled(HandshakeStatus.NEED_WRAP)).sendCloseNotify(Duration.INFINITE) }
            assertSame(
                com.ditchoom.transport.GoodbyeOutcome.PeerGone,
                recordsOver(Stalled(HandshakeStatus.NEED_WRAP)).sayGoodbye(),
            )
        }

    /** A handshake's engine that asks for a task it does not have, a record it does not seal, bytes it does not take. */
    @Test
    fun aHandshakeStepThatChangesNothingFails() {
        for (asks in listOf(HandshakeStatus.NEED_TASK, HandshakeStatus.NEED_WRAP, HandshakeStatus.NEED_UNWRAP)) {
            handshakeFails(NoRepeatEngine(Stalled(asks)), arrives = ARRIVED)
        }
    }

    /** A record larger than the room for it: the read that finds no room gives no bytes. */
    @Test
    fun aHandshakeReadThatBringsNothingFails() =
        handshakeFails(NoRepeatEngine(SSLContext.getDefault().createSSLEngine().waiting()), arrives = 0)

    /** A server engine waiting for the ClientHello. */
    private fun SSLEngine.waiting() = apply { useClientMode = false }

    private fun handshakeFails(
        engine: NoRepeatEngine,
        arrives: Int,
    ) = runBlocking {
        val handler =
            JvmTlsHandler(
                config = TlsConfig.Insecure,
                side = TlsSide.Client(Host("bench.test"), Port(443)),
                rawRead = { room, _ ->
                    if (arrives > 0) {
                        engine.startsAnew()
                        room.room().byteBuffer.put(ByteArray(arrives))
                    }
                    arrives
                },
                rawWrite = { _, _ -> error("the engine sealed nothing") },
                engineFor = { engine },
            )
        assertFailsWithFailure<TransportFailure.Tls> { handler.handshake(Duration.INFINITE) }
        Unit
    }

    private suspend fun assertFailsWithTls(
        where: String,
        call: suspend () -> Unit,
    ): TransportException {
        val thrown = runCatching { call() }.exceptionOrNull()
        if (thrown is AssertionError) throw AssertionError("$where: ${thrown.message}", thrown)
        val typed = assertIs<TransportException>(thrown, where)
        assertIs<TransportFailure.Tls>(typed.failure, where)
        return typed
    }

    private companion object {
        const val ARRIVED = 8
    }
}
