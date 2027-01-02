@file:OptIn(InternalBufferApi::class)

package com.ditchoom.io.testkit.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer

/**
 * The memory a [DatagramLinkRig] lends the rules of [DatagramLinkRules] (their slots and their datagrams), or a channel's config: it takes from
 * [delegate] and remembers every buffer, and the rig's [DatagramLinkRig.dispose] gives back what is left with [freeAll]. Where memory is not collected (wasm's
 * linear memory) a buffer nobody gave back is kept for every test after it. The rules free nothing themselves, so that a rule that fails half way
 * frees what it took too; a buffer given back twice is freed once.
 */
class RigMemory(
    private val delegate: BufferFactory = BufferFactory.Default,
) : BufferFactory {
    private val made = ArrayList<Tracked>()

    override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

    /** How many of the buffers this made are not given back yet. */
    val live: Int get() = made.count { !it.isFreed }

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = Tracked(delegate.allocate(size, byteOrder)).also { made.add(it) }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = delegate.wrap(array, byteOrder)

    /** Gives back every buffer this made and was not given back. */
    fun freeAll() {
        for (buffer in made) buffer.freeNativeMemory()
        made.clear()
    }

    private class Tracked(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        CloseableBuffer,
        BufferWrapper {
        private var freed = false

        override fun wrapped(): PlatformBuffer = inner

        override val isFreed: Boolean get() = freed

        override fun freeNativeMemory() {
            if (freed) return
            freed = true
            inner.freeNativeMemory()
        }
    }
}
