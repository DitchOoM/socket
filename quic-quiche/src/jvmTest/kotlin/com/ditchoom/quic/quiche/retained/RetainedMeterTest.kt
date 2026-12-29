package com.ditchoom.quic.quiche.retained

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The meter sees the memory of the pool the connections take theirs from: the "direct" count read 0 for it, and its gate held nothing.
 * In a process of its own: connections of the other cases still give theirs back in this one.
 */
class RetainedMeterTest {
    @Test
    fun poolRunsAreSeen() {
        val grew = grownWhere(HELD)
        val expected = RUNS.toLong() * RUN_BYTES
        // The JVM's own account puts a few bytes before each slab of 64 KiB, and macOS then hands out 80.
        assertTrue(grew in expected * 9 / 10..expected * 13 / 10, "$expected bytes were taken from the pool, and the meter saw $grew")
    }

    /** What the pool keeps for the next connection is the process's: a busy moment between two readings is no connection's memory. */
    @Test
    fun whatThePoolKeepsIdleIsNotCounted() {
        val grew = grownWhere(GIVEN_BACK)
        val idle = IDLE_RUNS * IDLE_RUN_BYTES
        assertTrue(grew < idle / 10, "$idle idle bytes of the pool, and the meter saw $grew more")
    }

    /** By how much the meter's native bytes grew in a process that did [what] between two readings. */
    private fun grownWhere(what: String): Long {
        val process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-XX:NativeMemoryTracking=summary",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                System.getProperty("java.class.path"),
                RetainedMeterTest::class.java.name,
                what,
            ).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return Regex("GREW (-?\\d+)")
            .find(said)
            ?.groupValues
            ?.get(1)
            ?.toLong() ?: error("the process said: $said")
    }

    companion object {
        private const val RUNS = 16_384
        private const val RUN_BYTES = 4_096

        // Four slabs of the pool, as many as CI's run had more at the second reading than at the first.
        private const val IDLE_RUNS = 64
        private const val IDLE_RUN_BYTES = 65_536
        private const val HELD = "held"
        private const val GIVEN_BACK = "given-back"

        @JvmStatic
        fun main(args: Array<String>) {
            val before = RetainedMeter.settledLeast().nativeBytes
            val held =
                when (val what = args.single()) {
                    HELD -> List(RUNS) { BufferPool.io.allocate(RUN_BYTES.bytes) }
                    GIVEN_BACK -> List(IDLE_RUNS) { BufferPool.io.allocate(IDLE_RUN_BYTES.bytes) }.onEach { it.freeNativeMemory() }
                    else -> error("no such process: $what")
                }
            val grew = RetainedMeter.settledLeast().nativeBytes - before
            check(held.isNotEmpty())
            println("GREW $grew")
        }
    }
}
