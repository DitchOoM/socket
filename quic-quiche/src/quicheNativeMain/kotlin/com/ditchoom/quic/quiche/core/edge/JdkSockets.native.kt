package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer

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
    role: SocketRole,
): SocketIo = socket.socket.never()

internal actual fun descriptorRef(io: NativeIo): SocketRef = socketRefOf { PollHandle.Descriptor(io.descriptor()) }

internal actual fun secondDescriptorRef(io: NativeIo): SocketRef = socketRefOf { PollHandle.Descriptor(io.secondDescriptor()) }
