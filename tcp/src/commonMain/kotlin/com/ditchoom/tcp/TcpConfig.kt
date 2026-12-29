@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.DescriptorLimitPolicy
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.time.Duration

/**
 * What one TCP connect or bind runs with: the shared [transport] settings and the TCP-only ones that `connectTcp` and
 * `bindTcp` take as typed parameters ([tlsMode] or [serverTlsMode], and [options]). The engines of every platform read this,
 * never a [TransportConfig] alone: that one names no TCP or TLS type.
 */
@InternalSocketApi
class TcpConfig private constructor(
    val transport: TransportConfig,
    val tlsMode: ClientTls,
    val serverTlsMode: ServerTls,
    val options: TcpOptions,
) {
    /** The TLS a connect completes, or null for plaintext. */
    val tls: TlsConfig? get() = tlsMode as? TlsConfig

    /** The TLS a server completes with every connection it accepts, or null for plaintext. */
    val serverTls: TlsServerConfig? get() = serverTlsMode as? TlsServerConfig

    /** This configuration with [factory] as its buffer factory. */
    fun withBufferFactory(factory: BufferFactory): TcpConfig =
        TcpConfig(transport.withBufferFactory(factory), tlsMode, serverTlsMode, options)

    /** This configuration over [transport]. */
    internal fun withTransport(transport: TransportConfig): TcpConfig = TcpConfig(transport, tlsMode, serverTlsMode, options)

    val bufferFactory: BufferFactory get() = transport.bufferFactory
    val readPolicy: Deadline get() = transport.readPolicy
    val writePolicy: Deadline get() = transport.writePolicy
    val connectTimeout: Duration get() = transport.connectTimeout
    val io: IoTuning get() = transport.io
    val nameResolution: NameResolution get() = transport.nameResolution
    val connectPacing: ConnectPacing get() = transport.connectPacing
    val heldBytes: ByteCount get() = transport.heldBytes
    val maxFrameBytes: ByteCount get() = transport.maxFrameBytes
    val watch: Watch get() = transport.watch
    val disclosure: Disclosure get() = transport.disclosure
    val slowStep: SlowStep get() = transport.slowStep
    val descriptorLimit: DescriptorLimitPolicy get() = transport.descriptorLimit
    val clocks: Clocks get() = transport.clocks
    val endWork: CoroutineDispatcher get() = transport.endWork
    val sendBudget: SendBudget get() = transport.sendBudget

    override fun equals(other: Any?): Boolean =
        other is TcpConfig &&
            transport == other.transport &&
            tlsMode == other.tlsMode &&
            serverTlsMode == other.serverTlsMode &&
            options == other.options

    override fun hashCode(): Int =
        ((31 * transport.hashCode() + tlsMode.hashCode()) * 31 + serverTlsMode.hashCode()) * 31 + options.hashCode()

    override fun toString(): String = "TcpConfig($transport, tls=$tlsMode, serverTls=$serverTlsMode, options=$options)"

    companion object {
        /** [transport] with a connect's [tls] and the TCP [options]. */
        fun client(
            transport: TransportConfig,
            tls: ClientTls = ClientTls.Plaintext,
            options: TcpOptions = TcpOptions.Default,
        ): TcpConfig = TcpConfig(transport, tls, ServerTls.Plaintext, options)

        /** [transport] with a server's [tls] and the TCP [options] of every connection it accepts. */
        fun server(
            transport: TransportConfig,
            tls: ServerTls = ServerTls.Plaintext,
            options: TcpOptions = TcpOptions.Default,
        ): TcpConfig = TcpConfig(transport, ClientTls.Plaintext, tls, options)

        /** The defaults: plaintext, no option. */
        val Default: TcpConfig = client(TransportConfig.Default)
    }
}

/**
 * This config for one accepted connection: with `Buffers` observed at any level, a seat of its own over its factory, named when
 * the server tells the accept; otherwise this config itself. Every platform's server calls it where it makes the accepted socket.
 */
@InternalSocketApi
fun TcpConfig.forAccepted(): TcpConfig {
    val memory = BufferSeat.unnamed(bufferFactory, watch)
    return if (memory === bufferFactory) this else withBufferFactory(memory)
}
