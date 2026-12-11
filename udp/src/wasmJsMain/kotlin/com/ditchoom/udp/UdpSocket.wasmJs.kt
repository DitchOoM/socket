package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.transport.AddressFamily
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddress

internal actual val defaultDatagramBufferFactory: BufferFactory = BufferFactory.Default

/** There is no raw UDP on wasmJs: every entry point throws [UnsupportedOperationException], as in a JS browser. */
@ExperimentalDatagramApi
actual object UdpSocket {
    actual suspend fun bind(
        localHost: String?,
        localPort: Int,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AddressedDatagramChannel = unsupported()

    actual suspend fun connect(
        remoteHost: String,
        remotePort: Int,
        localHost: String?,
        localPort: Int,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): ConnectedDatagramChannel = unsupported()

    actual suspend fun bindMulticast(
        port: Int,
        family: AddressFamily,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel = unsupported()

    actual suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress = unsupported()

    private fun unsupported(): Nothing = throw UnsupportedOperationException("UDP is not supported on wasmJs")
}
