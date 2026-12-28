package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes

/** Memory made from a connection's factory as [NativeBytes], or how making it failed. */
internal sealed interface MadeMemory {
    class Made(
        val bytes: NativeBytes,
    ) : MadeMemory

    /** The factory threw [failure], or made memory without an address; nothing was kept, so nothing leaks. */
    class Failed(
        val failure: Throwable,
    ) : MadeMemory
}

/** The factory made memory without an address, which the connect had checked it would not. */
internal class MemoryNotAddressable : Throwable()

/** [size] bytes from this factory, with their address; a throw or memory without an address is [MadeMemory.Failed]. */
internal fun BufferFactory.nativeBytes(size: Int): MadeMemory {
    val buffer =
        when (val asked = askFor(size.bytes)) {
            is Asked.Given -> asked.buffer
            is Asked.Refused -> return MadeMemory.Failed(asked.failure)
        }
    return when (val addressed = addressOf(buffer)) {
        is Addressing.Done ->
            when (val at = addressed.at) {
                is Addressed.Native -> MadeMemory.Made(at.bytes)
                is Addressed.NotAddressable -> MadeMemory.Failed(MemoryNotAddressable()).also { buffer.freeNativeMemory() }
            }
        is Addressing.Failed -> MadeMemory.Failed(addressed.failure).also { buffer.freeNativeMemory() }
    }
}

/** What asking a factory for a buffer came to. */
internal sealed interface Asked {
    class Given(
        val buffer: PlatformBuffer,
    ) : Asked

    /** The factory threw [failure]: it had no memory, on the JVM an [Error] and no exception. */
    class Refused(
        val failure: Throwable,
    ) : Asked
}

/** A buffer of [size] bytes from this factory, or what it threw. */
internal fun BufferFactory.askFor(
    size: ByteCount,
    byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
): Asked =
    try {
        Asked.Given(allocate(size, byteOrder))
    } catch (failure: Throwable) {
        Asked.Refused(failure)
    }

/** [NativeBytes.of] for [buffer], or what it threw. */
private sealed interface Addressing {
    class Done(
        val at: Addressed,
    ) : Addressing

    class Failed(
        val failure: Throwable,
    ) : Addressing
}

private fun addressOf(buffer: PlatformBuffer): Addressing =
    try {
        Addressing.Done(NativeBytes.of(buffer))
    } catch (failure: Throwable) {
        Addressing.Failed(failure)
    }
