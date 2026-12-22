@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize

/** Memory that counts what was taken and what is out; for tests of one thread. */
internal class CountsOut : BufferFactory by BufferFactory.Default {
    var taken = 0
        private set
    var out = 0
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        taken++
        out++
        return Counted(BufferFactory.Default.allocate(size, byteOrder))
    }

    private inner class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        private var given = false

        override fun wrapped(): PlatformBuffer = inner

        override fun freeNativeMemory() {
            check(!given)
            given = true
            out--
            inner.freeNativeMemory()
        }
    }
}

/** A value of four bytes. */
internal object Number : Codec<Int> {
    override val wireSize: WireSize = WireSize.exact(4.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: Int,
        context: EncodeContext,
    ) {
        buffer.writeInt(value)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Int = buffer.readInt()
}
