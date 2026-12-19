@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.encodeFacts
import com.ditchoom.tcp.Tcp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a connection's own place at its memory tells: totals at its end, growth, failures and, at Debug, each buffer. */
class BufferFactsTests {
    private val link = Where.Link("tcp#7")

    private fun seatAt(
        level: Level,
        inner: BufferFactory = BufferFactory.managed(),
    ): Pair<BufferFactory, Recorder<*>> {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val config = TransportConfig.Default.observe(Buffers.at(level), recorder)
        return BufferSeat.of(inner, config.watch, link) to recorder
    }

    private fun Recorder<*>.facts() = recording().of(Buffers).map { it.fact }

    @Test
    fun aConnectionThatGivesEverythingBackEndsWithAnInfoOfWhatItTookByClass() {
        val (memory, recorder) = seatAt(Level.Info)
        val a = memory.allocate(40.bytes)
        val b = memory.allocate(4096.bytes)
        val c = memory.allocate(4097.bytes)
        a.freeNativeMemory()
        b.freeNativeMemory()
        c.freeNativeMemory()
        BufferSeat.finish(memory)
        val ended = recorder.facts().single()
        assertIs<BuffersEnded>(ended)
        assertEquals(Level.Info, ended.level)
        assertEquals(link, ended.at)
        assertEquals(3L, ended.took.count)
        assertEquals(1L, ended.took[SizeClass.of(40)])
        assertEquals(1L, ended.took[SizeClass.of(4096)])
        assertEquals(1L, ended.took[SizeClass.of(4097)])
        assertEquals(ended.took, ended.gaveBack)
        assertTrue(ended.stillOut.isEmpty)
        assertEquals((40 + 4096 + 4097).bytes, ended.took.bytes)
        assertEquals((40 + 4096 + 4097).bytes, ended.mostOut)
    }

    @Test
    fun aConnectionThatEndsAndKeepsBuffersIsAWarningThatNamesThemAndWhoseTheyAre() {
        val (memory, recorder) = seatAt(Level.Info)
        val kept = memory.allocate(1000.bytes)
        val returned = memory.allocate(64.bytes)
        returned.freeNativeMemory()
        BufferSeat.finish(memory)
        BufferSeat.finish(memory) // told once
        val ended = recorder.facts().single()
        assertIs<BuffersEnded>(ended)
        assertEquals(Level.Warning, ended.level)
        assertEquals(link, ended.at)
        assertEquals(1L, ended.stillOut.count)
        assertEquals(1L, ended.stillOut[SizeClass.of(1000)])
        assertEquals(1000.bytes, ended.stillOut.bytes)
        assertTrue("stillOut=Buffers(count=1, bytes=1000 B" in ended.toString(), ended.toString())
        kept.freeNativeMemory()
    }

    @Test
    fun aBufferGivenBackTwiceIsCountedOnce() {
        val (memory, recorder) = seatAt(Level.Info)
        val one = memory.allocate(10.bytes)
        one.freeNativeMemory()
        one.freeNativeMemory()
        BufferSeat.finish(memory)
        val ended = recorder.facts().single() as BuffersEnded
        assertEquals(1L, ended.gaveBack.count)
        assertTrue(ended.stillOut.isEmpty)
    }

    @Test
    fun memoryThatKeepsGrowingIsToldAtEachDoublingFromTheFloorAndNamesTheConnection() {
        val (memory, recorder) = seatAt(Level.Info)
        val held = ArrayList<PlatformBuffer>()
        repeat(5) { held += memory.allocate((512 * 1024).bytes) }
        val growing = recorder.facts().filterIsInstance<BuffersGrowing>()
        // 2.5 MiB out: 1 MiB crossed after two buffers, 2 MiB after four.
        assertEquals(listOf(1024L * 1024, 2048L * 1024), growing.map { it.out.inWholeBytes })
        assertEquals(listOf(2L, 4L), growing.map { it.buffers })
        assertTrue(growing.all { it.at == link && it.level == Level.Warning })
        held.forEach { it.freeNativeMemory() }
    }

    @Test
    fun anAllocationThatFailsIsToldWithItsSizeAndTheErrorStillReachesTheCaller() {
        val boom = IllegalStateException("no memory")
        val failing =
            object : BufferFactory by BufferFactory.managed() {
                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer = throw boom
            }
        val (memory, recorder) = seatAt(Level.Info, failing)
        assertSame(boom, assertFailsWith<IllegalStateException> { memory.allocate(123.bytes) })
        val fact = recorder.facts().single()
        assertIs<BufferNotAllocated>(fact)
        assertEquals(123.bytes, fact.size)
        assertEquals(Level.Problem, fact.level)
        BufferSeat.finish(memory)
        assertTrue(recorder.facts().last().let { it is BuffersEnded && it.took.isEmpty })
    }

    @Test
    fun aGrowIsToldWithTheOldAndNewSize() {
        val (memory, recorder) = seatAt(Level.Info)
        (memory as BufferSeat).grew(64.bytes, 128.bytes)
        val fact = recorder.facts().single()
        assertIs<BufferGrew>(fact)
        assertEquals(64.bytes, fact.from)
        assertEquals(128.bytes, fact.to)
    }

    @Test
    fun eachBufferIsToldOnlyAtDebugAndInTheOrderItHappened() {
        val (info, infoRecorder) = seatAt(Level.Info)
        info.allocate(8.bytes).freeNativeMemory()
        assertTrue(infoRecorder.facts().isEmpty(), "nothing is told per buffer at Info")

        val (debug, recorder) = seatAt(Level.Debug)
        val one = debug.allocate(8.bytes)
        val two = debug.allocate(16.bytes)
        one.freeNativeMemory()
        two.freeNativeMemory()
        assertEquals(
            listOf("BufferTaken" to 8L, "BufferTaken" to 16L, "BufferGivenBack" to 8L, "BufferGivenBack" to 16L),
            recorder.facts().map {
                when (it) {
                    is BufferTaken -> "BufferTaken" to it.size.inWholeBytes
                    is BufferGivenBack -> "BufferGivenBack" to it.size.inWholeBytes
                    else -> error("unexpected $it")
                }
            },
        )
    }

    @Test
    fun withNoObserverOfBuffersTheFactoryIsUsedAsItIs() {
        val plain = BufferFactory.managed()
        assertSame(plain, BufferSeat.of(plain, TransportConfig.Default.watch, link))
        assertSame(plain, BufferSeat.unnamed(plain, TransportConfig.Default.watch))
        val otherLayer = TransportConfig.Default.observe(Tcp.Debug, Recorder(1.MiB, WhenFull.DropOldest))
        assertSame(plain, BufferSeat.of(plain, otherLayer.watch, link))
        BufferSeat.finish(plain) // not a seat: nothing happens
    }

    @Test
    fun aRouteAtAnyLevelOfBuffersGetsASeat() {
        val plain = BufferFactory.managed()
        for (level in listOf(Level.Debug, Level.Info, Level.Warning, Level.Problem)) {
            val config = TransportConfig.Default.observe(Buffers.at(level), Recorder(1.MiB, WhenFull.DropOldest))
            assertTrue(BufferSeat.of(plain, config.watch, link) is BufferSeat, "$level")
            assertTrue(BufferSeat.unnamed(plain, config.watch) is BufferSeat, "$level")
        }
    }

    /** What a seat at [level] tells for a connection that leaves one buffer out, one that fails to allocate, and one that grows. */
    private fun leakGrowthAndFailureAt(level: Level): List<BufferObserved> {
        val failing =
            object : BufferFactory by BufferFactory.managed() {
                var fail = false

                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer =
                    if (fail) throw IllegalStateException("no memory") else BufferFactory.managed().allocate(size, byteOrder)
            }
        val (memory, recorder) = seatAt(level, failing)
        BufferSeat.grew(memory, 64.bytes, 128.bytes)
        val big = memory.allocate(BufferSeat.GROWTH_FLOOR.bytes)
        failing.fail = true
        assertFailsWith<IllegalStateException> { memory.allocate(8.bytes) }
        BufferSeat.finish(memory)
        big.freeNativeMemory()
        return recorder.facts()
    }

    @Test
    fun anObserverAtProblemGetsOnlyTheFailedAllocation() {
        assertEquals(listOf("BufferNotAllocated"), leakGrowthAndFailureAt(Level.Problem).map { it::class.simpleName })
    }

    @Test
    fun anObserverAtWarningGetsTheWarningsAndTheProblemsAndNotTheGrowthOfARoom() {
        assertEquals(
            listOf("BuffersGrowing", "BufferNotAllocated", "BuffersEnded"),
            leakGrowthAndFailureAt(Level.Warning).map { it::class.simpleName },
        )
        assertEquals(Level.Warning, leakGrowthAndFailureAt(Level.Warning).last().level)
    }

    @Test
    fun anObserverAtInfoAlsoGetsTheGrowthOfARoom() {
        assertEquals(
            listOf("BufferGrew", "BuffersGrowing", "BufferNotAllocated", "BuffersEnded"),
            leakGrowthAndFailureAt(Level.Info).map { it::class.simpleName },
        )
    }

    @Test
    fun aCleanEndIsAnInfoThatAWarningObserverDoesNotGetAndAnInfoObserverDoes() {
        for (level in listOf(Level.Problem, Level.Warning, Level.Info)) {
            val (memory, recorder) = seatAt(level)
            memory.allocate(64.bytes).freeNativeMemory()
            BufferSeat.finish(memory)
            assertEquals(if (level == Level.Info) 1 else 0, recorder.facts().size, "$level")
        }
    }

    @Test
    fun theFactsGoThroughTheRecordingFileAndReadBackAsTheLinesAFactPrints() {
        val (memory, recorder) = seatAt(Level.Info)
        val kept = memory.allocate(300.bytes)
        BufferSeat.finish(memory)
        val file = recorder.recording().encodeFacts(BufferFactory.managed())
        val read = RecordingFile.read(file, BufferFactory.managed())
        assertIs<ReadBack.ForReading>(read)
        val line = read.lines.single { "BuffersEnded" in it }
        assertTrue("tcp#7" in line && "stillOut=Buffers(count=1, bytes=300 B" in line, line)
        kept.freeNativeMemory()
    }
}
