package com.ditchoom.quic.quiche.retained

import com.ditchoom.buffer.pool.BufferPool
import java.io.File
import java.lang.management.ManagementFactory
import javax.management.ObjectName

/**
 * What this JVM holds, read after the garbage is gone: the live heap, what the C allocator has out for us ([MallocInUse]), the resident set, the open
 * descriptors and (where procfs has them) the kernel's socket memory. A reading says nothing alone; the tests take the slope
 * between two counts of idle connections, so what the process holds before any connection is no part of the answer.
 */
internal object RetainedMeter {
    data class Reading(
        val heapBytes: Long,
        val nativeBytes: Long,
        /** What the process's buffer pool kept for the next connection, given back before [nativeBytes] was read: no connection's. */
        val poolIdleBytes: Long,
        val rssKb: Long,
        val descriptors: Long,
        val nativeCommittedKb: Long,
        /** `/proc/net/sockstat` "TCP: ... mem" in pages (host-wide, both ends of a loopback connection), or -1. */
        val kernelTcpMemPages: Long,
        /** `/proc/net/sockstat` "UDP: ... mem" in pages (host-wide), or -1. */
        val kernelUdpMemPages: Long,
        /** `/proc/meminfo` Slab in KB (host-wide: socket, inode and file structures of both loopback ends), or -1. */
        val kernelSlabKb: Long,
    )

    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.UnixOperatingSystemMXBean

    private val diagnostics = ObjectName("com.sun.management:type=DiagnosticCommand")

    private fun diagnostic(
        command: String,
        vararg args: String,
    ): String =
        ManagementFactory.getPlatformMBeanServer().invoke(
            diagnostics,
            command,
            arrayOf<Any>(arrayOf(*args)),
            arrayOf("[Ljava.lang.String;"),
        ) as String

    /** Collects until the heap stops shrinking, lets the loops go idle, then reads. */
    private fun settled(pid: Long): Reading {
        var last = Long.MAX_VALUE
        repeat(8) {
            System.gc()
            Thread.sleep(150)
            val used = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            if (used >= last - 4096) return@repeat
            last = used
        }
        System.gc()
        Thread.sleep(250)
        val heap = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        // The pool's slabs are 1 MiB each and up to 16 MiB of them stay idle, as many as the busiest moment so far asked for. That is the
        // process's, not a connection's: four more between two readings read as 1,414 B for each of 3,000 connections. A slab with a run that a
        // connection holds is not given back, so what connections keep stays in the reading.
        val withIdlePool = oursNow()
        BufferPool.io.trim()
        val nativeBytes = oursNow()
        return Reading(
            heapBytes = heap,
            nativeBytes = nativeBytes,
            poolIdleBytes = withIdlePool - nativeBytes,
            rssKb = rssKb(pid),
            descriptors = os.openFileDescriptorCount,
            nativeCommittedKb = nativeCommittedKb(),
            kernelTcpMemPages = sockstatMem("TCP"),
            kernelUdpMemPages = sockstatMem("UDP"),
            kernelSlabKb = slabKb(),
        )
    }

    private fun oursNow(): Long = MallocInUse.ours(diagnostic("vmNativeMemory", "summary", "scale=b"))

    /**
     * What stays: five readings, and of them the one with the least native memory. A reading takes the JVM's own C memory off by the JVM's
     * account, which holds no rounding of the allocator: while the compiler works, that rounding is 0.3 to 20 MB on top of what is ours. It comes
     * and goes; what is ours and kept is in every reading. One reading alone is a moment, so nobody outside gets one.
     */
    fun settledLeast(pid: Long = ProcessHandle.current().pid()): Reading {
        val readings = List(5) { settled(pid) }
        // Only the first one finds what the pool had kept: it gives it back.
        return readings.minBy { it.nativeBytes }.copy(poolIdleBytes = readings.first().poolIdleBytes)
    }

    fun rssKb(pid: Long): Long =
        try {
            val status = File("/proc/$pid/status")
            if (status.exists()) {
                status
                    .readLines()
                    .first { it.startsWith("VmRSS:") }
                    .substringAfter(':')
                    .trim()
                    .removeSuffix("kB")
                    .trim()
                    .toLong()
            } else {
                val process = ProcessBuilder("ps", "-o", "rss=", "-p", pid.toString()).start()
                process.inputStream
                    .bufferedReader()
                    .readText()
                    .trim()
                    .toLong()
            }
        } catch (_: Exception) {
            -1
        }

    private fun slabKb(): Long =
        try {
            File("/proc/meminfo")
                .readLines()
                .first { it.startsWith("Slab:") }
                .substringAfter(':')
                .trim()
                .removeSuffix("kB")
                .trim()
                .toLong()
        } catch (_: Exception) {
            -1
        }

    private fun sockstatMem(protocol: String): Long =
        try {
            File("/proc/net/sockstat").readLines().firstOrNull { it.startsWith("$protocol:") }?.let { line ->
                val words = line.split(' ')
                words[words.indexOf("mem") + 1].toLong()
            } ?: -1
        } catch (_: Exception) {
            -1
        }

    /** `-XX:NativeMemoryTracking=summary`'s total committed, or -1 with it off. */
    private fun nativeCommittedKb(): Long =
        try {
            val summary = diagnostic("vmNativeMemory", "summary")
            Regex("""Total: reserved=\d+KB, committed=(\d+)KB""")
                .find(summary)
                ?.groupValues
                ?.get(1)
                ?.toLong() ?: -1
        } catch (_: Exception) {
            -1
        }

    /** The NMT summary, or "" with tracking off. */
    fun nativeSummary(): String =
        try {
            diagnostic("vmNativeMemory", "summary")
        } catch (_: Exception) {
            ""
        }

    /** One class's row of a histogram. */
    data class ClassRow(
        val name: String,
        val instances: Long,
        val bytes: Long,
    )

    /**
     * The live objects' bytes of [rows]: exact, where the heap in use moves by one per cent from run to run with the ends of regions that the
     * collector left unused. Its own fillers of such ends are not counted.
     */
    fun liveBytes(rows: Map<String, ClassRow>): Long = rows.values.sumOf { if (FILLER in it.name) 0L else it.bytes }

    private const val FILLER = "jdk.internal.vm.Filler"

    fun histogram(): Map<String, ClassRow> {
        val text = diagnostic("gcClassHistogram")
        val rows = HashMap<String, ClassRow>()
        for (line in text.lines()) {
            val words = line.trim().split(Regex("\\s+"))
            if (words.size >= 4 && words[0].endsWith(":")) {
                rows[words[3]] = ClassRow(words[3], words[1].toLong(), words[2].toLong())
            }
        }
        return rows
    }

    /** The classes whose bytes grew most from [before] to [after], per connection of [connections]. */
    fun histogramDiff(
        before: Map<String, ClassRow>,
        after: Map<String, ClassRow>,
        connections: Int,
        top: Int = 400,
    ): String =
        after.values
            .map { row -> Triple(row, row.bytes - (before[row.name]?.bytes ?: 0), row.instances - (before[row.name]?.instances ?: 0)) }
            .sortedByDescending { it.second }
            .take(top)
            .joinToString("\n") { (row, bytes, instances) ->
                "  %8.1f B/conn %6.2f obj/conn  %s".format(bytes.toDouble() / connections, instances.toDouble() / connections, row.name)
            }
}
