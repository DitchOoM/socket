@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A connection's own pool keeps its buffers while they are used, and none a while after: what an idle connection costs. */
class QuietTrimTests {
    private class Counting : BufferFactory by BufferFactory.Default {
        var made = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made++
            return BufferFactory.Default.allocate(size, byteOrder)
        }
    }

    private val clock = HandClock()
    private val factory = Counting()
    private val source =
        ReadBufferSource(
            TcpConfig.client(TransportConfig.Default.leaked().withBufferFactory(factory)),
            WhenQuiet.GivesBack(clock, Dispatchers.Unconfined),
        )

    private fun oneMessage() = source.giveBackRaw(source.takeRaw(1_000.bytes))

    private fun timersSet(): Int = generateSequence { clock.sleeps.tryReceive().getOrNull() }.count()

    @Test
    fun aBusyConnectionReusesItsBufferAndAQuietOneKeepsNone() {
        repeat(100) {
            oneMessage()
            clock.advance(WhenQuiet.QUIET / 10)
        }
        assertEquals(1, factory.made, "a busy connection's buffer is reused")
        assertTrue(timersSet() <= 11, "one timer each second, not one each message")
        repeat(2) { clock.advance(WhenQuiet.QUIET) }
        oneMessage()
        assertEquals(2, factory.made, "the quiet connection still kept its buffer")
    }

    @Test
    fun aQuietConnectionHasNoTimer() {
        oneMessage()
        repeat(3) { clock.advance(WhenQuiet.QUIET) }
        timersSet()
        repeat(3) { clock.advance(WhenQuiet.QUIET) }
        assertEquals(0, timersSet())
    }

    @Test
    fun aClosedSourceSetsNoTimer() {
        val out = source.takeRaw(1_000.bytes)
        oneMessage()
        source.close()
        timersSet()
        source.giveBackRaw(out)
        clock.advance(WhenQuiet.QUIET + 1.milliseconds)
        assertEquals(0, timersSet())
    }
}
