@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.isProcessNetworkFactory
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A connection that observes its buffers sits behind a seat over its factory, and observing must not change the path it takes: a
 * seat over the process's factory is the process's factory, so its idle reads go through the bank. A buffer that moves to the bank
 * is given back by the seat that took it, once: the connection does not end with it still out, and whoever frees it later neither
 * counts it nor frees it a second time.
 */
class SeatOverProcessFactoryTests {
    private val link = Where.Link("quic#1")

    private fun seat(): Pair<com.ditchoom.buffer.BufferFactory, Recorder<*>> {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val config = TransportConfig.Default.observe(Buffers.at(Level.Info), recorder)
        return BufferSeat.of(TransportConfig.Default.bufferFactory, config.watch, link) to recorder
    }

    @Test
    fun aSeatOverTheProcessFactoryIsTheProcessFactoryAndAnObservedConnectionKeepsItsHome() {
        val (memory, _) = seat()
        assertTrue(memory is BufferSeat, "the config observes Buffers, so the connection has a seat")
        assertTrue(isProcessNetworkFactory(memory))
        assertSame(IdleHome.Process, IdleRead().homeOf(memory))
    }

    @Test
    fun aBufferThatMovesToTheBankIsGivenBackByTheSeatThatTookItAndFreedOnce() {
        val (memory, recorder) = seat()
        val idle = IdleRead()
        val baseline = PoolRuns.rawOut()
        val data = idle.take(64 * 1024, memory)
        assertEquals(baseline + 1, PoolRuns.rawOut(), "the read's buffer is a run of the pool")
        idle.keep(data, idle.homeOf(memory))
        BufferSeat.finish(memory)
        val ended =
            recorder
                .recording()
                .of(Buffers)
                .map { it.fact }
                .single()
        assertIs<BuffersEnded>(ended)
        assertTrue(ended.stillOut.isEmpty, "the buffer in the bank is not the connection's any more: ${ended.stillOut}")
        assertEquals(1L, ended.took.count)
        assertEquals(1L, ended.gaveBack.count)
        // Another connection of the process takes it from the bank, frees it; a bank drain frees what is left: one give-back to the pool each.
        val other = IdleRead().take(64 * 1024, BufferPool.io)
        other.buffer.freeNativeMemory()
        IdleReadBank.process.drain()
        assertEquals(baseline, PoolRuns.rawOut(), "every run is back, none twice")
    }

    @Test
    fun aSeatOverACountingWrapperOfTheProcessPoolIsTheProcessFactoryToo() {
        val owned = OwnedFactory.of("seat")
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val config = TransportConfig.Default.withBufferFactory(owned).observe(Buffers.at(Level.Info), recorder)
        val memory = BufferSeat.of(config.bufferFactory, config.watch, link)
        assertTrue(memory is BufferSeat)
        assertTrue(isProcessNetworkFactory(memory))
    }
}
