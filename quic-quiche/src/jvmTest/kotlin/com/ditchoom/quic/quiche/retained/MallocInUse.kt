package com.ditchoom.quic.quiche.retained

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SegmentAllocator
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_LONG

/**
 * The bytes the C allocator has out, as it counts them itself ([bytes]), and those of them that are ours ([ours]): the buffer pool's slabs,
 * direct buffers, what the native libraries hold. The JVM's own (its collector's tables, compiled code) move by tens of MB while
 * connections are opened, and it keeps an account of them, which is taken off. The JDK's "direct" buffer count sees none of the
 * pool's memory, and the resident set moves with what the allocator keeps for later.
 */
internal object MallocInUse {
    private val linker = Linker.nativeLinker()

    private val read: () -> Long =
        System.getProperty("os.name").let { os ->
            when {
                os == "Mac OS X" -> darwin()
                os == "Linux" -> glibc()
                else -> error("no count of the C allocator's bytes on $os")
            }
        }

    fun bytes(): Long = read()

    /** [bytes] without what the JVM took for itself, by its summary [nmt] (`vmNativeMemory summary scale=b`), read at the same time. */
    fun ours(nmt: String): Long = bytes() - (field(TOTAL, nmt) - field(OTHER, nmt))

    private fun field(
        pattern: Regex,
        nmt: String,
    ): Long =
        (
            pattern.find(
                nmt,
            ) ?: error(
                "no $pattern in the JVM's native memory summary: run with -XX:NativeMemoryTracking=summary\n$nmt",
            )
        ).groupValues[1].toLong()

    /** All the JVM accounts for, and in it what Java code took: `Unsafe` and foreign memory, the pool's among it. */
    private val TOTAL = Regex("""Total: .*\n\s*malloc: (\d+)""")
    private val OTHER = Regex("""\bOther \(reserved=.*\n\s*\(malloc=(\d+)""")

    /** `malloc_zone_statistics(NULL, out)`, all zones: `{ unsigned blocks; size_t in_use, max_in_use, allocated }`. */
    private fun darwin(): () -> Long {
        val call = linker.downcallHandle(symbol("malloc_zone_statistics"), FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
        return {
            Arena.ofConfined().use { arena ->
                val statistics = arena.allocate(4 * WORD, WORD)
                call.invokeWithArguments(MemorySegment.NULL, statistics)
                statistics.get(JAVA_LONG, WORD)
            }
        }
    }

    /** `mallinfo2()` (glibc 2.33), all arenas: `uordblks`, field 7, and what has a mapping of its own, `hblkhd`, field 4. */
    private fun glibc(): () -> Long {
        val info = MemoryLayout.structLayout(MemoryLayout.sequenceLayout(10, JAVA_LONG))
        val call = linker.downcallHandle(symbol("mallinfo2"), FunctionDescriptor.of(info))
        return {
            Arena.ofConfined().use { arena ->
                val allocator = SegmentAllocator { size, alignment -> arena.allocate(size, alignment) }
                val fields = call.invokeWithArguments(allocator) as MemorySegment
                fields.getAtIndex(JAVA_LONG, 7) + fields.getAtIndex(JAVA_LONG, 4)
            }
        }
    }

    private fun symbol(name: String): MemorySegment =
        linker.defaultLookup().find(name).orElseThrow { IllegalStateException("the C library has no $name") }

    private const val WORD = 8L
}
