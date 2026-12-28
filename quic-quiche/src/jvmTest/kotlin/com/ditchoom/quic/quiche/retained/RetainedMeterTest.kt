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
        val process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-XX:NativeMemoryTracking=summary",
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                System.getProperty("java.class.path"),
                RetainedMeterTest::class.java.name,
            ).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        process.waitFor()
        val grew =
            Regex("GREW (-?\\d+)")
                .find(said)
                ?.groupValues
                ?.get(1)
                ?.toLong() ?: error("the process said: $said")
        val expected = RUNS.toLong() * RUN_BYTES
        // The JVM's own account puts a few bytes before each slab of 64 KiB, and macOS then hands out 80.
        assertTrue(grew in expected * 9 / 10..expected * 13 / 10, "$expected bytes were taken from the pool, and the meter saw $grew")
    }

    companion object {
        private const val RUNS = 16_384
        private const val RUN_BYTES = 4_096

        @JvmStatic
        fun main(args: Array<String>) {
            val before = RetainedMeter.settledLeast().nativeBytes
            val held = List(RUNS) { BufferPool.io.allocate(RUN_BYTES.bytes) }
            val grew = RetainedMeter.settledLeast().nativeBytes - before
            check(held.size == RUNS)
            println("GREW $grew")
        }
    }
}
