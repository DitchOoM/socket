package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quicBufferFactory
import com.ditchoom.transport.StagedMemory
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.stagedIfManaged
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [TransportConfig.quicBufferFactory] resolves what a QUIC connection allocates from. QUIC hands buffer *addresses* to native
 * code on every platform, so a managed/heap factory cannot be handed over as it is: it is staged in `BufferPool.io` (the
 * boundary copy counted and told to the observer, see `ManagedFactoryTests`) instead of refused at setup. Pure + fast: no native
 * lib, no I/O.
 */
class QuicBufferFactoryGuardTest {
    @Test
    fun defaultResolvesToNativeNetworkFactory() {
        // The untouched default must keep working — it resolves the Default sentinel to network().
        val resolved = TransportConfig.Default.quicBufferFactory()
        assertSame(BufferPool.io, resolved, "Default must resolve to the native network() factory")
    }

    @Test
    fun explicitNativeFactoryIsHonored() {
        val native = BufferFactory.deterministic()
        assertSame(native, TransportConfig.Default.withBufferFactory(native).quicBufferFactory())
    }

    @Test
    fun managedHeapFactoryIsStagedInTheIoPoolNotRefused() {
        val managed = BufferFactory.managed()
        val resolved = TransportConfig.Default.withBufferFactory(managed).quicBufferFactory()
        val staged = assertIs<StagedMemory>(resolved, "a managed factory works: QUIC stages it in BufferPool.io")
        assertSame(managed, staged.injected)
        assertTrue(staged.allocatesNativeMemory, "the staged memory is what native code reads")
        assertEquals(0L, staged.copiedBytes)
    }

    @Test
    fun aNativeFactoryIsNotStaged() {
        val native = BufferFactory.deterministic()
        assertSame(native, native.stagedIfManaged())
        assertSame(BufferPool.io, BufferPool.io.stagedIfManaged())
    }
}
