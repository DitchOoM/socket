package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value

/** A TCP socket option [TcpOptions] can turn on. */
enum class TcpOption {
    /** TCP_NODELAY: Nagle's algorithm off. */
    NoDelay,

    /** SO_KEEPALIVE. */
    KeepAlive,

    /** SO_REUSEADDR. */
    ReuseAddress,
}

/** The size of a kernel socket buffer: the system's ([System]), or [Bytes]. */
sealed interface KernelBuffer {
    /** Left as the system sizes it. */
    data object System : KernelBuffer

    /** Set to [size] bytes; the kernel may round or cap it. */
    @Value
    class Bytes internal constructor(
        val size: ByteCount,
    ) : KernelBuffer
}

/**
 * A TCP connection's socket options: [Default] turns none on and leaves the kernel's buffer sizes, and each `with` answers a new
 * value. Passed as `options` to `connectTcp`, `bindTcp` and `TcpConnection.transport`; a server's options apply to every
 * connection it accepts.
 *
 * ```
 * connectTcp(Dial("example.com", 7000), options = TcpOptions.Default.withNoDelay().withReceiveBuffer(4.MiB)) { ... }
 * ```
 */
class TcpOptions private constructor(
    /** The options turned on; every other is left as the platform has it (off). */
    val enabled: Set<TcpOption>,
    /** SO_RCVBUF: the kernel's receive window for the socket. */
    val receiveBuffer: KernelBuffer,
    /** SO_SNDBUF: the kernel's send buffer for the socket. */
    val sendBuffer: KernelBuffer,
) {
    private fun with(
        enabled: Set<TcpOption> = this.enabled,
        receiveBuffer: KernelBuffer = this.receiveBuffer,
        sendBuffer: KernelBuffer = this.sendBuffer,
    ): TcpOptions = TcpOptions(enabled, receiveBuffer, sendBuffer)

    /** TCP_NODELAY on: small writes leave at once (WebSocket, MQTT, HTTP). */
    fun withNoDelay(): TcpOptions = with(enabled = enabled + TcpOption.NoDelay)

    /** SO_KEEPALIVE on: the kernel probes an idle connection. */
    fun withKeepAlive(): TcpOptions = with(enabled = enabled + TcpOption.KeepAlive)

    /** SO_REUSEADDR on. */
    fun withReuseAddress(): TcpOptions = with(enabled = enabled + TcpOption.ReuseAddress)

    /** SO_RCVBUF of [bytes]. */
    fun withReceiveBuffer(bytes: ByteCount): TcpOptions = with(receiveBuffer = KernelBuffer.Bytes(bytes))

    /** SO_SNDBUF of [bytes]. */
    fun withSendBuffer(bytes: ByteCount): TcpOptions = with(sendBuffer = KernelBuffer.Bytes(bytes))

    override fun equals(other: Any?): Boolean =
        other is TcpOptions && enabled == other.enabled && receiveBuffer == other.receiveBuffer && sendBuffer == other.sendBuffer

    override fun hashCode(): Int = (31 * enabled.hashCode() + receiveBuffer.hashCode()) * 31 + sendBuffer.hashCode()

    override fun toString(): String = "TcpOptions(enabled=$enabled, receiveBuffer=$receiveBuffer, sendBuffer=$sendBuffer)"

    companion object {
        /** No option turned on, the kernel's own buffer sizes. */
        val Default: TcpOptions = TcpOptions(emptySet(), KernelBuffer.System, KernelBuffer.System)
    }
}
