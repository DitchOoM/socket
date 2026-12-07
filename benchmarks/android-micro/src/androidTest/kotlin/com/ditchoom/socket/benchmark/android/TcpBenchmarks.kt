package com.ditchoom.socket.benchmark.android

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration

/**
 * TCP over loopback in the minified test process, one class per transport so a run can alternate their order
 * (`am instrument -e class …Nio2TcpBenchmarks` then `…LoopTcpBenchmarks`, and the reverse). The shapes are
 * benchmarks/jvm's TcpRoundTrip and TcpBurst; Microbenchmark's JSON median is the number to compare.
 */
abstract class TcpBenchmarks(
    private val backend: TcpBackend,
) {
    @get:Rule
    val benchmarkRule = BenchmarkRule()

    /** One connection, 64 bytes each way. */
    @Test
    fun roundTrip64() = roundTrip(64)

    /** One connection, 1 KiB each way. */
    @Test
    fun roundTrip1024() = roundTrip(1024)

    /** 8 writers x 64 messages of 16 bytes on one connection, until the server has drained them all. */
    @Test
    fun burst16() {
        AndroidTcpLoopback(backend, mode = AndroidTcpLoopback.Mode.Drain).use { loopback ->
            val client = loopback.clients.single()
            val messages = Array(WRITERS * PER_WRITER) { filledBuffer(16) }
            try {
                benchmarkRule.measureRepeated {
                    val target = loopback.received.get() + WRITERS.toLong() * PER_WRITER * 16
                    runBlocking(Dispatchers.Default) {
                        coroutineScope {
                            repeat(WRITERS) { w ->
                                launch {
                                    repeat(PER_WRITER) { i ->
                                        val m = messages[w * PER_WRITER + i]
                                        m.position(0)
                                        client.writeFully(m, Duration.INFINITE)
                                    }
                                }
                            }
                        }
                    }
                    while (loopback.received.get() < target) Thread.yield()
                }
            } finally {
                messages.forEach { it.freeIfNeeded() }
            }
        }
    }

    private fun roundTrip(size: Int) {
        AndroidTcpLoopback(backend).use { loopback ->
            val client = loopback.clients.single()
            val request = filledBuffer(size)
            try {
                benchmarkRule.measureRepeated { runBlocking { client.roundTrip(request) } }
            } finally {
                request.freeIfNeeded()
            }
        }
    }

    private companion object {
        const val WRITERS = 8
        const val PER_WRITER = 64
    }
}

@RunWith(AndroidJUnit4::class)
class Nio2TcpBenchmarks : TcpBenchmarks(TcpBackend.Nio2)

@RunWith(AndroidJUnit4::class)
class LoopTcpBenchmarks : TcpBenchmarks(TcpBackend.Loop)
