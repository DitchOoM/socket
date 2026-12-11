package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import okhttp3.internal.http2.Hpack
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit

/**
 * One pass over every hpack-test-case story (254 stories, 26,838 blocks), each story one connection's context: this
 * module's [HpackDecoder] (one decoder, emptied between stories) against OkHttp 5.3.2's `Hpack.Reader` (one per story, as
 * OkHttp makes one per connection). Scores are per block; `-prof gc` gives bytes per block.
 */
internal class HpackCorpus {
    private val stories = HpackVectorTest.stories()
    val blocks = stories.sumOf { it.second.size }
    private val ourWires: Array<Array<ReadBuffer>> =
        Array(stories.size) { k -> Array(stories[k].second.size) { i -> buffer(stories[k].second[i].wire) } }
    private val sizes: Array<IntArray> =
        Array(stories.size) { k -> IntArray(stories[k].second.size) { i -> stories[k].second[i].tableSize } }
    private val okWires: Array<Array<okio.ByteString>> =
        Array(stories.size) { k -> Array(stories[k].second.size) { i -> okio.ByteString.of(*stories[k].second[i].wire) } }
    private val maxTable = IntArray(stories.size) { k -> stories[k].second.maxOf { it.tableSize } }
    private val decoder =
        HpackDecoder(1 shl 16, HeadLimits.Default.withMaxHeadBytes((1 shl 20).bytes).withMaxFields(4096), BufferFactory.managed())

    init {
        check(blocks == BLOCKS) { "the corpus has $blocks blocks; @OperationsPerInvocation says $BLOCKS" }
    }

    fun ours(): Int {
        var sink = 0
        val d = decoder
        for (k in ourWires.indices) {
            d.table.resize(0)
            d.sizeLimit = 1 shl 16
            d.table.resize(4096)
            val story = ourWires[k]
            val size = sizes[k]
            for (i in story.indices) {
                val w = story[i]
                d.sizeLimit = size[i]
                if (d.decode(w, 0, w.limit(), HpackDecoder.RAW) != HpackDecoder.OK) error("story $k case $i")
                sink += d.fields.size
            }
        }
        return sink
    }

    fun okhttp(): Int {
        var sink = 0
        for (k in okWires.indices) {
            val source = okio.Buffer()
            val reader = Hpack.Reader(source, maxTable[k], maxTable[k])
            for (w in okWires[k]) {
                source.write(w)
                reader.readHeaders()
                sink += reader.getAndResetHeaderList().size
            }
        }
        return sink
    }

    companion object {
        const val BLOCKS = 26_838
    }
}

/** The A/B on a quiet heap. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(HpackCorpus.BLOCKS)
open class HpackDecode {
    private lateinit var corpus: HpackCorpus

    @Setup(Level.Trial)
    fun setUp() {
        corpus = HpackCorpus()
    }

    @Benchmark
    fun ours(): Int = corpus.ours()

    @Benchmark
    fun okhttp(): Int = corpus.okhttp()
}

/**
 * The A/B on a 1 GiB G1 heap that an application thread keeps busy: it holds a ~256 MiB live set in a ring and replaces
 * entries at a fixed ~256 MiB/s, so young collections run, promote and mix with old regions, whichever decoder is measured.
 * The decoder's own garbage is then paid in more frequent collections; the pauses fall on both arms.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(HpackCorpus.BLOCKS)
@Fork(jvmArgsAppend = ["-Xms1g", "-Xmx1g", "-XX:+UseG1GC"])
open class HpackDecodeUnderHeapPressure {
    private lateinit var corpus: HpackCorpus
    private lateinit var churn: Churn

    @Setup(Level.Trial)
    fun setUp() {
        corpus = HpackCorpus()
        churn = Churn().also { it.start() }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        churn.running = false
        churn.join()
    }

    @Benchmark
    fun ours(): Int = corpus.ours()

    @Benchmark
    fun okhttp(): Int = corpus.okhttp()

    private class Churn : Thread("heap-churn") {
        @Volatile var running = true
        private val ring = arrayOfNulls<ByteArray>(SLOTS)

        init {
            isDaemon = true
        }

        override fun run() {
            var at = 0
            var seed = 0x9E3779B9.toInt()
            val start = System.nanoTime()
            var bytes = 0L
            while (running) {
                // Paced: no faster than RATE bytes per second.
                val due = start + bytes * 1_000_000_000L / RATE
                while (System.nanoTime() < due) onSpinWait()
                seed = seed * 1_103_515_245 + 12_345
                val n = 64 + ((seed ushr 8) and 0x3FF)
                ring[at] = ByteArray(n)
                at = (at + 1) % SLOTS
                bytes += n + 16
            }
        }

        companion object {
            const val SLOTS = 1 shl 19 // ~ 512 Ki entries of 64..1087 B: ~ 300 MiB live
            const val RATE = 256L shl 20
        }
    }
}
