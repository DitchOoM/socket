package com.ditchoom.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.transport.BoundaryCopies
import com.ditchoom.transport.InternalSocketApi

/** A transport copied bytes from managed memory into native staging while a test held it to none: [bytes] bytes, from [factory]. */
class ManagedCopyException internal constructor(
    val bytes: Int,
    factory: String,
) : IllegalStateException(
        "$bytes B copied from managed memory into native staging; the factory $factory is managed, give the transport a native one (BufferPool.io)",
    )

/**
 * [this] with strict native memory: the first time a transport copies bytes from one of its managed buffers into native
 * staging, the operation throws [ManagedCopyException], so the test fails at the first copy instead of passing slowly.
 * Use it on the factory a test injects (`TransportConfig.Default.withBufferFactory(factory.strictNoManagedCopies())`) to
 * pin that a path is copy-free. A managed factory works without it (the copy is counted and told to the observer), so only
 * the tests that claim "no copy" turn it on. It adds no allocation to an allocation, and nothing to a path that copies none.
 */
@OptIn(InternalSocketApi::class)
fun BufferFactory.strictNoManagedCopies(): BufferFactory = StrictNativeMemory(this)

@OptIn(InternalSocketApi::class)
private class StrictNativeMemory(
    private val delegate: BufferFactory,
) : BufferFactory by delegate,
    BoundaryCopies {
    override fun copied(bytes: Int): Unit = throw ManagedCopyException(bytes, delegate.toString())

    override fun toString(): String = "StrictNativeMemory($delegate)"
}
