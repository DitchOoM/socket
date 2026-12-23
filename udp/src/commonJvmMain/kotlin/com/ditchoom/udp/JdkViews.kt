package com.ditchoom.udp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.unwrapFully
import java.nio.ByteBuffer
import java.util.IdentityHashMap

/** A block as the JDK sees it. */
internal sealed interface JdkView {
    class Of(
        val bytes: ByteBuffer,
    ) : JdkView

    /** The block is no memory of the JDK's. */
    data object None : JdkView
}

/** A new view of [memory]. */
internal fun jdkViewOf(memory: PlatformBuffer): JdkView {
    val inner = memory.unwrapFully()
    return if (inner is BaseJvmBuffer) JdkView.Of(inner.byteBuffer.duplicate()) else JdkView.None
}

/**
 * The JDK view of each block a caller lends, made once per block: a caller that lends a pool's buffers one at a time costs no view per call. It
 * holds at most [atMost] blocks and starts over then, so a caller that lends a new block each time does not make the link keep them all.
 */
internal class JdkViews(
    private val atMost: Int = 256,
) {
    private val views = IdentityHashMap<PlatformBuffer, JdkView>()

    /** How many blocks it holds. */
    val held: Int get() = views.size

    fun of(memory: PlatformBuffer): JdkView {
        val known = views[memory]
        if (known != null) return known
        if (views.size >= atMost) views.clear()
        return jdkViewOf(memory).also { views[memory] = it }
    }
}
