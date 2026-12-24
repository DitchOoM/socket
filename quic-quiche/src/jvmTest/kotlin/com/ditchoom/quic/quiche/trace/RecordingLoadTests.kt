package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Clocks
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.testshared.ChildJvm
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.future
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What a thousand recorders cost: the threads their sinks are called on, the processor time of an event, and what is lost. Measured in a
 * process of its own, without the coroutine debugger of the tests, and printed; asserted is only what no machine's speed changes.
 */
class RecordingLoadTests {
    @Test
    fun aThousandConnectionsWithOneSink() = measured(sinks = 1)

    @Test
    fun aThousandConnectionsWithASinkEach() = measured(sinks = RecordingLoad.CONNECTIONS)

    private fun measured(sinks: Int) {
        val child =
            ChildJvm
                .of(RecordingLoad::class.java, ChildJvm.nativeAccess())
                .apply { command().add("$sinks") }
                .redirectErrorStream(false)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        child.inputStream.bufferedReader().forEachLine { println("[recording load] $it") }
        assertEquals(0, child.waitFor())
    }
}

/** The process of [RecordingLoadTests]. */
internal object RecordingLoad {
    const val CONNECTIONS = 1_000
    private const val EVENTS = 300

    /** Of all connections together, less than half of what has room. */
    private const val PACED = 30
    private const val ROUNDS = 5

    @JvmStatic
    fun main(args: Array<String>) {
        // As the closes of all connections wait on one.
        val oneThread = Dispatchers.Default.limitedParallelism(1)
        for (burst in listOf(EVENTS, PACED)) {
            repeat(ROUNDS) { CoroutineScope(oneThread).future { load(args.single().toInt(), burst) }.get() }
        }
    }

    /** Every connection records [burst] events, then all are waited for, and so on. */
    private suspend fun load(
        sinks: Int,
        burst: Int,
    ) = coroutineScope {
        val memory = (TraceMemory.of(RecordingWrites.Gathered.Default, Clocks.System) as TraceMemory.Made.Ok<TraceMemory>).value
        val inside = AtomicInteger()
        val threads = AtomicInteger()
        val heard = AtomicLong()
        val lost = AtomicLong()
        val apps =
            List(sinks) {
                object : TraceSink {
                    override fun emit(event: TraceEvent) {
                        threads.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
                        when (event) {
                            is TraceEvent.Drop -> lost.addAndGet(event.message.substringBefore(' ').toLong())
                            else -> heard.incrementAndGet()
                        }
                        inside.decrementAndGet()
                    }
                }
            }
        val recorders = List(CONNECTIONS) { memory.sinkFor(apps[it % sinks]) }
        val before = processorNanos()
        for (n in 1..EVENTS) {
            val event = TraceEvent.TimerFired(n.toLong().nanoseconds)
            for (recorder in recorders) recorder.emit(event)
            if (n % burst == 0) check(recorders.map { async { it.flush(2.minutes) } }.awaitAll().all { it })
        }
        val spent = processorNanos() - before
        memory.letGo()
        val total = EVENTS.toLong() * CONNECTIONS
        println("$sinks sinks, bursts of $burst: ${threads.get()} threads at once, ${spent / total} ns/event, ${lost.get()} of $total lost")
        check(heard.get() + lost.get() == total) { "every event is heard or told of" }
        check(burst == EVENTS || lost.get() == 0L) { "it all has room" }
    }

    /** Of the whole process: the recording's threads come and go. */
    private fun processorNanos(): Long =
        (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime
}
