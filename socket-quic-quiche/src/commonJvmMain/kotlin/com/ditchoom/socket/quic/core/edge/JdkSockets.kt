package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.loop.SocketRef
import com.ditchoom.socket.quic.NativeSocketRefusal
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.RouteProbeFailure
import com.ditchoom.socket.quic.SocketRefusal
import com.ditchoom.socket.quic.core.loop.LoopIo
import com.ditchoom.socket.quic.core.ready.SocketRefs
import com.ditchoom.socket.quic.core.udp.ChannelConnect
import com.ditchoom.socket.quic.core.udp.DontFragment
import com.ditchoom.socket.quic.core.udp.JdkBacked
import com.ditchoom.socket.quic.core.udp.JdkBytes
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.NativeIo
import com.ditchoom.socket.quic.core.udp.NioOneByOne
import com.ditchoom.socket.quic.core.udp.Pinning
import com.ditchoom.socket.quic.core.udp.SendView
import com.ditchoom.socket.quic.core.udp.Sibling
import com.ditchoom.socket.quic.core.udp.SocketBuffers
import com.ditchoom.socket.quic.core.udp.SocketPeer
import com.ditchoom.socket.quic.core.udp.applyTo
import com.ditchoom.socket.quic.core.udp.connectChannel
import com.ditchoom.socket.quic.core.udp.forbidFragmentation
import com.ditchoom.socket.quic.core.udp.pinned
import com.ditchoom.socket.quic.core.udp.toPathKey
import com.ditchoom.socket.quic.toInetSocketAddress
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

internal actual fun jdkSocketIo(
    socket: StackSocket.Jdk,
    sends: List<NativeBytes>,
    maxPeersCached: Int,
): SocketIo {
    val nio = NioOneByOne(socket.socket.channel, sends.map { SendView(it, jdkView(it)) }, socket.loop.receiveViews.views, maxPeersCached)
    return SocketIo(nio, SocketRefs(SocketRef(Supplier { nio.channel }), SocketRef(Supplier { nio.secondChannel })))
}

internal actual fun descriptorRef(io: NativeIo): SocketRef = SocketRef(IntSupplier { io.descriptor() })

internal actual fun secondDescriptorRef(io: NativeIo): SocketRef = SocketRef(IntSupplier { io.secondDescriptor() })

internal actual fun siblingRef(sibling: Sibling): SocketRef {
    val fd = sibling.cell.descriptor()
    return SocketRef(IntSupplier { fd })
}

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
