package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.transport.loop.PollHandle
import com.ditchoom.transport.loop.SocketRef
import com.ditchoom.transport.loop.socketRefOf

/** Kotlin/Native has no JDK: no value of this type exists. */
internal actual class JdkSocket private constructor(
    private val impossible: Nothing,
) {
    fun never(): Nothing = impossible
}

internal actual fun closeJdkSocket(socket: JdkSocket): Unit = socket.never()

internal actual fun openJdkSocket(
    io: LoopIo.Jdk,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    pin: FirstPin,
): StackSocket.Jdk = io.receiveViews.never()

internal actual fun jdkSocketIo(
    socket: StackSocket.Jdk,
    sends: List<NativeBytes>,
    maxPeersCached: Int,
): SocketIo = socket.socket.never()

internal actual fun descriptorRef(io: NativeIo): SocketRef = socketRefOf { PollHandle.Descriptor(io.descriptor()) }

internal actual fun secondDescriptorRef(io: NativeIo): SocketRef = socketRefOf { PollHandle.Descriptor(io.secondDescriptor()) }
