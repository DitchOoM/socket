package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.udp.ChannelConnect
import com.ditchoom.quic.quiche.core.udp.DontFragment
import com.ditchoom.quic.quiche.core.udp.JdkBacked
import com.ditchoom.quic.quiche.core.udp.JdkBytes
import com.ditchoom.quic.quiche.core.udp.JdkIoMode
import com.ditchoom.quic.quiche.core.udp.LinkBatchIo
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.NioOneByOne
import com.ditchoom.quic.quiche.core.udp.Pinning
import com.ditchoom.quic.quiche.core.udp.SendView
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.applyTo
import com.ditchoom.quic.quiche.core.udp.connectChannel
import com.ditchoom.quic.quiche.core.udp.forbidFragmentation
import com.ditchoom.quic.quiche.core.udp.pinned
import com.ditchoom.quic.quiche.core.udp.reopenedChannel
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.toInetSocketAddress
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import java.util.function.IntSupplier
import java.util.function.Supplier

internal actual class JdkSocket(
    val channel: DatagramChannel,
    /** Whether the channel sends with DF, as it was set at open. */
    val dontFragment: DontFragment = DontFragment.NotOffered,
)

internal actual fun closeJdkSocket(socket: JdkSocket) = socket.channel.close()

internal actual fun openJdkSocket(
    io: LoopIo.Jdk,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    pin: FirstPin,
): StackSocket.Jdk {
    val channel = DatagramChannel.open()
    var opened = false
    try {
        val granted = buffers.applyTo(channel)
        val dontFragment = channel.forbidFragmentation()
        pinFirst(channel, pin)
        channel.bind(bind.toInetSocketAddress() ?: unresolved())
        when (peer) {
            is SocketPeer.Connected ->
                when (val connected = connectChannel(channel, peer.peer.toInetSocketAddress() ?: unresolved())) {
                    is ChannelConnect.Connected -> Unit
                    is ChannelConnect.Refused -> raise(pin.jdkOpenFailed(connected.thrown), QuicCloseCircumstance.HandshakeFailed)
                }
            is SocketPeer.Unconnected -> Unit
        }
        channel.configureBlocking(false)
        val local = channel.localAddress
        if (local !is InetSocketAddress) unresolved()
        opened = true
        return StackSocket.Jdk(JdkSocket(channel, dontFragment), io, SocketBound(local.toPathKey(), granted))
    } finally {
        if (!opened) channel.close()
    }
}

/** Pins [channel] to [pin]'s radio before it binds; a pin the platform refused raises the radio offering no path. */
private fun pinFirst(
    channel: DatagramChannel,
    pin: FirstPin,
) {
    when (pin) {
        is FirstPin.Default -> Unit
        is FirstPin.Radio ->
            when (val pinned = pinned(channel, pin.pin)) {
                is Pinning.Pinned -> Unit
                is Pinning.Refused -> raise(pin.noPath(pinned.thrown.throwable), QuicCloseCircumstance.HandshakeFailed)
                is Pinning.Unpinnable ->
                    raise(pin.noPath(NativeSocketRefusal(SocketRefusal.EUnpinnable)), QuicCloseCircumstance.HandshakeFailed)
            }
    }
}

@OptIn(InternalDatagramLoopApi::class)
internal actual fun jdkSocketIo(
    socket: StackSocket.Jdk,
    sends: List<NativeBytes>,
    maxPeersCached: Int,
): SocketIo {
    if (JdkIoMode.current == JdkIoMode.Link) {
        val opened = JdkDatagramEngine().adopt(socket.socket.channel) { old -> reopenedChannel(old) }
        val link = LinkBatchIo(opened, maxPeersCached)
        return SocketIo(link, SocketRefs(SocketRef(Supplier { link.channel }), SocketRef(Supplier { link.channel })))
    }
    val nio = NioOneByOne(socket.socket.channel, sends.map { SendView(it, jdkView(it)) }, socket.loop.receiveViews.views, maxPeersCached)
    return SocketIo(nio, SocketRefs(SocketRef(Supplier { nio.channel }), SocketRef(Supplier { nio.secondChannel })))
}

internal actual fun descriptorRef(io: NativeIo): SocketRef = SocketRef(IntSupplier { io.descriptor() })

internal actual fun secondDescriptorRef(io: NativeIo): SocketRef = SocketRef(IntSupplier { io.secondDescriptor() })

/** The JDK view a channel writes [bytes] through. */
private fun jdkView(bytes: NativeBytes): JdkBytes =
    when (val backed = JdkBytes.of(bytes)) {
        is JdkBacked.Backed -> backed.bytes
        is JdkBacked.NotJdkBacked -> raise(Raised.FactoryNotNative(bytes.owner), QuicCloseCircumstance.HandshakeFailed)
    }

private fun unresolved(): Nothing =
    raise(Raised.RouteUnresolved(RouteProbeFailure.SourceAddressUnknown), QuicCloseCircumstance.HandshakeFailed)

/** A JVM has no Network.framework: no value of this type exists. */
internal actual class NwSocket private constructor(
    private val impossible: Nothing,
) {
    fun never(): Nothing = impossible
}

internal actual fun closeNwSocket(socket: NwSocket): Unit = socket.never()

internal actual fun nwSocketIo(
    socket: StackSocket.Network,
    wake: () -> Unit,
): SocketIo = socket.socket.never()
