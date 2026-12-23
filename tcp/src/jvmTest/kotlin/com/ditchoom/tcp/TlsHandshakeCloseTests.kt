package com.ditchoom.tcp

import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The peer that ends the handshake, not a record read. Two shapes, each failing with a typed [TransportException] rather than a
 * bare exception or a spin:
 *  - a real engine (the JDK's, and the client Android ships, Conscrypt) answering its ClientHello with a plaintext alert or
 *    nothing at all: the engine opens or refuses it, and the handshake ends typed;
 *  - the engine reporting, over the stack's own handshake code, that the peer's direction is over (CLOSED) or that a record did
 *    not fit the room (BUFFER_OVERFLOW): a scripted engine drives those two exactly, and each is a typed [TransportFailure.Tls].
 *
 * [NoRepeatEngine] fails a read that asks the engine the same again.
 */
class TlsHandshakeCloseTests {
    /** What the handshake of a client ends with, for one answer of the peer. */
    private sealed interface Ends {
        /** The engine refused the answer, and the connection fails as [fault], its detail naming [alert] when the engine tells it. */
        class Refused(
            val fault: KClass<out TransportFailure.Tls>,
            val alert: String?,
        ) : Ends

        /** The engine took the answer as nothing it must act on (a warning it may ignore, or no bytes) and waited: the stream's end is the end. */
        data object StreamEnd : Ends

        /** The offer of application protocols was refused: the alert no_application_protocol, as its own type. */
        data object NoProtocol : Ends
    }

    /** One answer of the peer to our ClientHello, and what each engine makes of it. Why the engines differ is on the rows. */
    private class Row(
        val what: String,
        val answer: ByteArray,
        val jdk: Ends,
        val conscrypt: Ends,
    )

    private val alertRows =
        listOf(
            Row(
                "close_notify (warning 0)",
                alertRecord(1, 0),
                Ends.Refused(TlsFault.HandshakeFailed::class, "closed"),
                Ends.Refused(TlsFault.HandshakeFailed::class, "closed"),
            ),
            // A warning other than close_notify is ignorable: both engines wait for more, and the stream's end is what ends the handshake.
            Row("user_canceled (warning 90)", alertRecord(1, 90), Ends.StreamEnd, Ends.StreamEnd),
            // The JDK ends the handshake at any other warning, Conscrypt reads on. Every fatal alert is a row of TlsAlertOutcomeTests.
            Row(
                "unrecognized_name (warning 112)",
                alertRecord(1, 112),
                Ends.Refused(TlsFault.RefusedByPeer::class, "unrecognized_name (112)"),
                Ends.StreamEnd,
            ),
            // Both engines tell this one apart: the server accepts none of the protocols offered.
            Row("no_application_protocol (fatal 120)", alertRecord(2, 120), Ends.NoProtocol, Ends.NoProtocol),
            Row("no bytes at all", ByteArray(0), Ends.StreamEnd, Ends.StreamEnd),
        )

    /**
     * Every answer of the peer, against each engine, ends the handshake the way the table says. A row that fails here is a change of
     * an engine (a JDK or Conscrypt release) or of what this stack makes of it: read the row's reason before moving it.
     */
    @Test
    fun eachAnswerOfThePeerEndsTheHandshakeAsTheTableSays() {
        for ((name, provider) in listOf("jdk" to null, "conscrypt" to Conscrypt.newProvider())) {
            for (row in alertRows) {
                val where = "$name, ${row.what}"
                val thrown = handshakeAnsweredWith(row.answer) { NoRepeatEngine(clientEngineOf(provider)) }
                val typed = assertIs<TransportException>(thrown, "$where: expected a typed TransportException, got $thrown")
                val expected = if (provider == null) row.jdk else row.conscrypt
                when (expected) {
                    is Ends.Refused -> {
                        val failure = typed.failure
                        assertEquals(expected.fault, failure::class, "$where: $failure")
                        expected.alert?.let {
                            assertTrue(
                                it in failure.description,
                                "$where: the detail names $it: ${failure.description}",
                            )
                        }
                    }
                    Ends.StreamEnd -> assertEquals<TransportFailure>(TransportFailure.Closed.EndOfStream, typed.failure, where)
                    Ends.NoProtocol -> assertIs<TransportFailure.Tls.NoApplicationProtocol>(typed.failure, where)
                }
            }
        }
    }

    @Test
    fun theEngineSayingThePeerIsDoneFailsAsATlsHandshakeFailure() {
        val thrown = handshakeAnsweredWith(byteArrayOf(0x16, 0x03, 0x03)) { ScriptedHandshakeEngine(clientEngineOf(null), Status.CLOSED) }
        val typed = assertIs<TransportException>(thrown)
        assertIs<TransportFailure.Tls>(typed.failure, "a peer close during the handshake is a TLS failure, got ${typed.failure}")
    }

    @Test
    fun theEngineSayingARecordDidNotFitFailsAsATlsHandshakeFailure() {
        val thrown =
            handshakeAnsweredWith(byteArrayOf(0x16, 0x03, 0x03)) { ScriptedHandshakeEngine(clientEngineOf(null), Status.BUFFER_OVERFLOW) }
        val typed = assertIs<TransportException>(thrown)
        assertIs<TransportFailure.Tls>(typed.failure, "a record too large for the handshake is a TLS failure, got ${typed.failure}")
    }

    /** A client engine that only ever reports [onUnwrap] from an unwrap while it waits for a flight, for the two ends the stack must type. */
    private class ScriptedHandshakeEngine(
        private val real: SSLEngine,
        private val onUnwrap: Status,
    ) : SSLEngine() {
        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult {
            val consumed = if (onUnwrap == Status.CLOSED) src.remaining() else 0
            src.position(src.position() + consumed)
            return SSLEngineResult(onUnwrap, HandshakeStatus.NEED_UNWRAP, consumed, 0)
        }

        override fun getHandshakeStatus(): HandshakeStatus = HandshakeStatus.NEED_UNWRAP

        override fun beginHandshake() = Unit

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult = real.wrap(srcs, offset, length, dst)

        override fun closeInbound() = real.closeInbound()

        override fun isInboundDone(): Boolean = real.isInboundDone

        override fun closeOutbound() = real.closeOutbound()

        override fun isOutboundDone(): Boolean = real.isOutboundDone

        override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites

        override fun getEnabledCipherSuites(): Array<String> = real.enabledCipherSuites

        override fun setEnabledCipherSuites(suites: Array<out String>) = real.setEnabledCipherSuites(suites)

        override fun getSupportedProtocols(): Array<String> = real.supportedProtocols

        override fun getEnabledProtocols(): Array<String> = real.enabledProtocols

        override fun setEnabledProtocols(protocols: Array<out String>) = real.setEnabledProtocols(protocols)

        override fun getSession() = real.session

        override fun setUseClientMode(mode: Boolean) = real.setUseClientMode(mode)

        override fun getUseClientMode(): Boolean = real.useClientMode

        override fun setNeedClientAuth(need: Boolean) = real.setNeedClientAuth(need)

        override fun getNeedClientAuth(): Boolean = real.needClientAuth

        override fun setWantClientAuth(want: Boolean) = real.setWantClientAuth(want)

        override fun getWantClientAuth(): Boolean = real.wantClientAuth

        override fun setEnableSessionCreation(flag: Boolean) = real.setEnableSessionCreation(flag)

        override fun getEnableSessionCreation(): Boolean = real.enableSessionCreation

        override fun getDelegatedTask(): Runnable? = real.delegatedTask

        override fun getSSLParameters() = real.sslParameters

        override fun setSSLParameters(params: javax.net.ssl.SSLParameters) = real.setSSLParameters(params)
    }
}
