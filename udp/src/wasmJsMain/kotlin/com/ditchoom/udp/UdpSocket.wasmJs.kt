@file:MustUseReturnValues

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.UdpNotOpened
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.OnePeerDatagramChannel

internal actual val defaultDatagramBufferFactory: BufferFactory = BufferFactory.Default

/** There is no raw UDP on wasmJs: every entry point throws [UnsupportedOperationException], as in a JS browser. */
@ExperimentalDatagramApi
actual object UdpSocket {
    @InternalSocketApi
    actual suspend fun bind(
        at: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        binding: NetworkBinding,
    ): AnyPeerDatagramChannel = unsupported()

    @InternalSocketApi
    actual suspend fun connect(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        binding: NetworkBinding,
    ): OnePeerDatagramChannel = unsupported()

    @InternalSocketApi
    actual suspend fun bindMulticast(
        port: LocalPort,
        family: IpFamily,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel = unsupported()

    actual suspend fun resolve(
        host: Host,
        port: Port,
    ): Outcome<SocketAddress, UdpNotOpened> = withoutLookup(host, port)

    private fun unsupported(): Nothing = throw UnsupportedOperationException("UDP is not supported on wasmJs")
}

/** The browser and Node open `UdpSocket` over the platform's own API: there is no datagram engine, so `openDatagramLink` answers `NoDatagramEngine`. */
internal actual fun engineOfThisHost(factory: com.ditchoom.buffer.BufferFactory): EngineFound = EngineFound.Unavailable(NoEngine.WasmHost)

internal actual suspend fun prepareLinkOpen() = Unit
