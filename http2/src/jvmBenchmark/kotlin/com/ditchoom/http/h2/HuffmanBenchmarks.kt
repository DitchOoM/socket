package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Huffman
import com.ditchoom.http.PrefixedInteger
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import java.util.concurrent.TimeUnit

// Huffman alone, on every Huffman string of the corpus (191,928 strings, 2,997,116 octets): http-core's decoder against
// the nibble table it replaced, kept here as the reference.
private object Codes {
    val codes: IntArray = field("CODES")
    val lengths: IntArray = field("LENGTHS")

    private fun field(name: String): IntArray =
        Huffman::class.java.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(null) as IntArray
        }

    val child0 = IntArray(512)
    val child1 = IntArray(512)
    val nodes: Int

    init {
        var next = 1
        for (sym in 0..256) {
            val code = codes[sym]
            var node = 0
            for (i in lengths[sym] - 1 downTo 0) {
                val bit = (code ushr i) and 1
                val children = if (bit == 1) child1 else child0
                if (i == 0) {
                    children[node] = -sym - 1
                } else {
                    if (children[node] == 0) children[node] = next++
                    node = children[node]
                }
            }
        }
        nodes = next
    }
}

internal object NibbleHuffman {
    private const val EMITS = 1 shl 9
    private const val FAILS = 1 shl 10
    private val STEPS = IntArray(Codes.nodes * 16)
    private val ACCEPTS = IntArray(Codes.nodes)

    init {
        for (state in 0 until Codes.nodes) {
            for (nibble in 0 until 16) {
                var node = state
                var entry = 0
                for (b in 3 downTo 0) {
                    val bit = (nibble ushr b) and 1
                    val c = if (bit == 1) Codes.child1[node] else Codes.child0[node]
                    if (c < 0) {
                        val sym = -c - 1
                        if (sym == 256) {
                            entry = entry or FAILS
                            node = 0
                            break
                        }
                        entry = entry or EMITS or (sym shl 16)
                        node = 0
                    } else {
                        node = c
                    }
                }
                STEPS[state * 16 + nibble] = entry or node
            }
        }
        var node = 0
        ACCEPTS[0] = 1
        for (depth in 1..7) {
            node = Codes.child1[node]
            if (node <= 0) break
            ACCEPTS[node] = 1
        }
    }

    fun decode(
        source: ReadBuffer,
        from: Int,
        to: Int,
        out: WriteBuffer,
    ): Int {
        var state = 0
        var p = out.position()
        val start = p
        val limit = out.limit()
        for (i in from until to) {
            val octet = source[i].toInt() and 0xFF
            var step = STEPS[(state shl 4) or (octet ushr 4)]
            if (step and (FAILS or EMITS) != 0) {
                if (step and FAILS != 0) return -1
                if (p == limit) return -2
                out[p++] = (step ushr 16).toByte()
            }
            state = step and 0x1FF
            step = STEPS[(state shl 4) or (octet and 0xF)]
            if (step and (FAILS or EMITS) != 0) {
                if (step and FAILS != 0) return -1
                if (p == limit) return -2
                out[p++] = (step ushr 16).toByte()
            }
            state = step and 0x1FF
        }
        out.position(p)
        return if (ACCEPTS[state] == 1) p - start else -1
    }
}

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class HuffmanOnly {
    private lateinit var wires: Array<ReadBuffer>
    private lateinit var spans: IntArray // wire index, from, to
    private val out: PlatformBuffer = BufferFactory.managed().allocate((1 shl 16).bytes)

    @Setup(Level.Trial)
    fun setUp() {
        val stories = HpackVectorTest.stories()
        val ws = ArrayList<ReadBuffer>()
        val sp = ArrayList<Int>()
        for ((_, story) in stories) {
            for (c in story) {
                val w = buffer(c.wire)
                val k = ws.size
                ws += w
                var at = 0
                val to = c.wire.size
                while (at < to) {
                    val b = w[at].toInt() and 0xFF
                    if (b and 0x80 != 0) {
                        at += PrefixedInteger.octets(PrefixedInteger.read(w, at, to, 7))
                    } else if (b and 0xE0 == 0x20) {
                        at += PrefixedInteger.octets(PrefixedInteger.read(w, at, to, 5))
                    } else {
                        val prefix = if (b and 0xC0 == 0x40) 6 else 4
                        val r = PrefixedInteger.read(w, at, to, prefix)
                        at += PrefixedInteger.octets(r)
                        repeat(if (PrefixedInteger.value(r) == 0) 2 else 1) {
                            val h = w[at].toInt() and 0x80 != 0
                            val s = PrefixedInteger.read(w, at, to, 7)
                            val start = at + PrefixedInteger.octets(s)
                            val end = start + PrefixedInteger.value(s)
                            if (h) {
                                sp += k
                                sp += start
                                sp += end
                            }
                            at = end
                        }
                    }
                }
            }
        }
        wires = ws.toTypedArray()
        spans = sp.toIntArray()
        // Both agree on every string.
        for (j in spans.indices step 3) {
            val w = wires[spans[j]]
            out.resetForWrite()
            val a = Huffman.decode(w, spans[j + 1], spans[j + 2], out)
            val s1 = out.position()
            out.resetForWrite()
            val b = NibbleHuffman.decode(w, spans[j + 1], spans[j + 2], out)
            check(a == b && a == s1) { "string ${j / 3}: $a $b" }
        }
        println("huffman strings: ${spans.size / 3}, octets: ${(spans.indices step 3).sumOf { spans[it + 2] - spans[it + 1] }}")
    }

    @Benchmark
    fun current(): Int {
        var n = 0
        val s = spans
        for (j in s.indices step 3) {
            out.resetForWrite()
            n += Huffman.decode(wires[s[j]], s[j + 1], s[j + 2], out)
        }
        return n
    }

    @Benchmark
    fun nibble(): Int {
        var n = 0
        val s = spans
        for (j in s.indices step 3) {
            out.resetForWrite()
            n += NibbleHuffman.decode(wires[s[j]], s[j + 1], s[j + 2], out)
        }
        return n
    }
}
