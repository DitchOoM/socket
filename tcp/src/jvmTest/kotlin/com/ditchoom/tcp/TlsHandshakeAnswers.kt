@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.runBlocking
import java.security.Provider
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** An alert record (RFC 8446 section 6): content type 21, legacy version, [level] and [description]. */
internal fun alertRecord(
    level: Int,
    description: Int,
): ByteArray = byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, level.toByte(), description.toByte())

/**
 * Runs a client handshake whose only answer to its ClientHello is [serverFlight] bytes, then end of stream, with its engine
 * made by [engineFor]; a read is a new start for a [NoRepeatEngine]. Returns what [JvmTlsHandler.handshake] threw.
 */
internal fun handshakeAnsweredWith(
    serverFlight: ByteArray,
    afterTheFailure: (JvmTlsHandler) -> Unit = {},
    engineFor: (SSLEngine) -> SSLEngine,
): Throwable {
    val factory = BufferFactory.managed()
    var delivered = false
    lateinit var engine: SSLEngine
    val handler =
        JvmTlsHandler(
            config = TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped),
            side = TlsSide.Client(Host("names.test"), Port(443)),
            rawRead = { room, _ ->
                (engine as? NoRepeatEngine)?.startsAnew()
                if (delivered) throw TransportException(TransportFailure.Closed.EndOfStream)
                delivered = true
                val into = room.room().byteBuffer
                val n = minOf(into.remaining(), serverFlight.size)
                into.put(serverFlight, 0, n)
                n
            },
            rawWrite = { from, _ -> from.byteBuffer.remaining().also { from.byteBuffer.position(from.byteBuffer.limit()) } },
            bufferFactory = factory,
            plaintexts = plaintextsOf(factory),
            ciphertextBytes = RECORD_ROOM,
            engineFor = { made -> engineFor(made).also { engine = it } },
            clock = Clocks.System.monotonic,
            answerWithin = Duration.INFINITE,
        )
    val failure =
        runCatching { runBlocking { handler.handshake(10.seconds) } }.exceptionOrNull()
            ?: return AssertionError("the handshake did not fail")
    afterTheFailure(handler)
    return failure
}

internal fun clientEngineOf(provider: Provider?): SSLEngine {
    val context = if (provider != null) SSLContext.getInstance("TLS", provider) else SSLContext.getInstance("TLS")
    return context.apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("names.test", 443).apply { useClientMode = true }
}
