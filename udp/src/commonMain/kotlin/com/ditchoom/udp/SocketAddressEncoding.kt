@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddress

/**
 * A native C `sockaddr` materialized from a [SocketAddress] for a native call. Holds the backing native buffer so it can
 * be [free]d once nothing references the pointer.
 */
@InternalDatagramLoopApi
class EncodedSockAddr(
    private val buffer: PlatformBuffer,
    val address: Long,
    val length: Int,
) {
    fun free() = buffer.freeNativeMemory()
}

/**
 * Encode [addr] into a fresh native buffer as C `sockaddr` bytes for a native call (quiche's `recv_info` / `send_info` /
 * `connect`, a datagram engine's send record), through the one differential-tested [SocketAddressCodec].
 *
 * The buffer comes from [bufferFactory], which must allocate native memory on every platform (JVM DirectByteBuffer,
 * K/N malloc), so [EncodedSockAddr.address] is a valid pointer. A call that stores the *pointer* needs the encoding kept
 * until the owner releases it; one that copies inline can free it at once.
 */
@InternalDatagramLoopApi
fun SocketAddressCodec.encodeToNative(
    addr: SocketAddress,
    bufferFactory: BufferFactory,
): EncodedSockAddr {
    val size = wireSize(addr, EncodeContext.Empty).min
    val buffer = bufferFactory.allocate(size)
    encode(buffer, addr, EncodeContext.Empty)
    buffer.resetForRead()
    val address = buffer.nativeMemoryAccess!!.nativeAddress.toLong()
    return EncodedSockAddr(buffer, address, size.toIntOrThrow())
}
