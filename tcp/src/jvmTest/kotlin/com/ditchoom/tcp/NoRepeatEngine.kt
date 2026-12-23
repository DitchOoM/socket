package com.ditchoom.tcp

import java.nio.ByteBuffer
import java.util.function.BiFunction
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession

/**
 * [engine], failing the test at the second of two equal calls that both moved no byte and left it asking for the same:
 * within one read, a caller that repeats such a call repeats it for ever. New bytes, or a new read, start anew ([startsAnew]).
 */
internal open class NoRepeatEngine(
    private val engine: SSLEngine,
) : SSLEngine() {
    private var idle = ""

    fun startsAnew() {
        idle = ""
    }

    private fun moved(
        call: String,
        result: SSLEngineResult,
    ): SSLEngineResult {
        val now =
            if (result.bytesConsumed() + result.bytesProduced() > 0) "" else "$call: ${result.status}, ${result.handshakeStatus}"
        if (now.isNotEmpty() && now == idle) throw AssertionError("the same call again though nothing moved: $now")
        idle = now
        return result
    }

    override fun wrap(
        srcs: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
        dst: ByteBuffer,
    ): SSLEngineResult = moved("wrap", engine.wrap(srcs, offset, length, dst))

    override fun unwrap(
        src: ByteBuffer,
        dsts: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): SSLEngineResult = moved("unwrap", engine.unwrap(src, dsts, offset, length))

    override fun getDelegatedTask(): Runnable? {
        val task = engine.delegatedTask
        val now = if (task == null && handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) "no task" else ""
        if (now.isNotEmpty() && now == idle) throw AssertionError("asked again for a task the engine does not have")
        idle = now
        return task
    }

    override fun closeInbound() = engine.closeInbound()

    override fun isInboundDone(): Boolean = engine.isInboundDone

    override fun closeOutbound() = engine.closeOutbound()

    override fun isOutboundDone(): Boolean = engine.isOutboundDone

    override fun getSupportedCipherSuites(): Array<String> = engine.supportedCipherSuites

    override fun getEnabledCipherSuites(): Array<String> = engine.enabledCipherSuites

    override fun setEnabledCipherSuites(suites: Array<out String>) = engine.setEnabledCipherSuites(suites)

    override fun getSupportedProtocols(): Array<String> = engine.supportedProtocols

    override fun getEnabledProtocols(): Array<String> = engine.enabledProtocols

    override fun setEnabledProtocols(protocols: Array<out String>) = engine.setEnabledProtocols(protocols)

    override fun getSession(): SSLSession = engine.session

    override fun beginHandshake() = engine.beginHandshake()

    override fun getHandshakeStatus(): SSLEngineResult.HandshakeStatus = engine.handshakeStatus

    override fun setUseClientMode(mode: Boolean) = engine.setUseClientMode(mode)

    override fun getUseClientMode(): Boolean = engine.useClientMode

    override fun setNeedClientAuth(need: Boolean) = engine.setNeedClientAuth(need)

    override fun getNeedClientAuth(): Boolean = engine.needClientAuth

    override fun setWantClientAuth(want: Boolean) = engine.setWantClientAuth(want)

    override fun getWantClientAuth(): Boolean = engine.wantClientAuth

    override fun setEnableSessionCreation(flag: Boolean) = engine.setEnableSessionCreation(flag)

    override fun getEnableSessionCreation(): Boolean = engine.enableSessionCreation

    override fun getSSLParameters(): SSLParameters = engine.sslParameters

    override fun setSSLParameters(params: SSLParameters) = engine.setSSLParameters(params)

    override fun getApplicationProtocol(): String? = engine.applicationProtocol

    override fun getHandshakeApplicationProtocol(): String? = engine.handshakeApplicationProtocol

    override fun setHandshakeApplicationProtocolSelector(selector: BiFunction<SSLEngine, List<String>, String>?) =
        engine.setHandshakeApplicationProtocolSelector(selector)

    override fun getHandshakeApplicationProtocolSelector(): BiFunction<SSLEngine, List<String>, String>? =
        engine.handshakeApplicationProtocolSelector
}
