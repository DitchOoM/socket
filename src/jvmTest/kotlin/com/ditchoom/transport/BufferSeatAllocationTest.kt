@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a connection's memory facts cost. Off, the connection keeps the factory it was given and nothing is counted: choosing it
 * and finishing it allocate 0 bytes. Observed at any level, each buffer costs the wrapper that notes its give-back and nothing else (no
 * fact is built per buffer below Debug).
 */
class BufferSeatAllocationTest {
    private val link = Where.Link("tcp#1")

    @Test
    fun withNoObserverChoosingAndFinishingTheSeatAllocateNothing() {
        val factory = BufferFactory.managed()
        val watch = TransportConfig.Default.watch
        var kept: BufferFactory = factory

        fun once() {
            kept = BufferSeat.of(factory, watch, link)
            BufferSeat.finish(kept)
        }
        repeat(WARM_UP) { once() }
        val bytes = AllocationWindows.smallestOf { repeat(MEASURED) { once() } }
        assertSame(factory, kept)
        assertEquals(0.0, bytes.toDouble() / MEASURED, "an unobserved connection allocated for its seat")
    }

    @Test
    fun observedAtInfoABufferCostsOnlyItsWrapper() = aBufferCostsOnlyItsWrapperAt(Level.Info)

    @Test
    fun observedAtWarningABufferCostsOnlyItsWrapper() = aBufferCostsOnlyItsWrapperAt(Level.Warning)

    @Test
    fun observedAtProblemABufferCostsOnlyItsWrapper() = aBufferCostsOnlyItsWrapperAt(Level.Problem)

    @Test
    fun observedByEveryLayerAtWarningABufferCostsOnlyItsWrapper() {
        val config = TransportConfig.Default.observe(AllLayers.Warning, Recorder(1.MiB, WhenFull.DropOldest))
        costOf(config, "every layer at warning")
    }

    private fun aBufferCostsOnlyItsWrapperAt(level: Level) {
        val config = TransportConfig.Default.observe(Buffers.at(level), Recorder(1.MiB, WhenFull.DropOldest))
        costOf(config, "buffers at $level")
    }

    private fun costOf(
        config: TransportConfig,
        what: String,
    ) {
        val plain = BufferFactory.managed()
        val seat = BufferSeat.of(plain, config.watch, link)
        assertTrue(seat is BufferSeat)

        fun through(factory: BufferFactory) = factory.allocate(64.bytes).freeNativeMemory()
        repeat(WARM_UP) {
            through(plain)
            through(seat)
        }
        val base = AllocationWindows.smallestOf { repeat(MEASURED) { through(plain) } } / MEASURED
        val seated = AllocationWindows.smallestOf { repeat(MEASURED) { through(seat) } } / MEASURED
        println("[buffer seat: $what] +${seated - base} bytes per take and give-back (plain $base, seated $seated)")
        assertTrue(seated - base in 1..MOST_EXTRA, "a seated buffer cost ${seated - base} bytes more than a plain one")
    }

    private companion object {
        const val WARM_UP = 50_000
        const val MEASURED = 20_000
        const val MOST_EXTRA = 96L
    }
}
