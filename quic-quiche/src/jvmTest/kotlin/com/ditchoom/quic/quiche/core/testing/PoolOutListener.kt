package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.edge.IdleReadBank
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.edge.PoolRuns
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.withCoreServer
import com.ditchoom.quic.quiche.core.loop.LoopPlacing
import com.ditchoom.quic.quiche.echoAcrossAMove
import com.ditchoom.quic.quiche.wildcardOf
import com.ditchoom.quic.quiche.withEchoListener
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ApplicationProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import java.io.File
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * Every test class gives back the runs of the process's I/O pool ([PoolRuns]) it took. A run taken and not given back pins its
 * whole slab, the slab is direct memory the process holds until it exits, and on JDK 21 the test JVM's direct memory is capped,
 * so one class's leak is the `OutOfMemoryError` of a class that runs after it.
 *
 * The listener reads the pool's runs out when a class starts and again when it ends. A class that ends with more out than it
 * began with is written to the file named by `quiche.poolOut.violations`, which `:quic-quiche:jvmTest` reads when the tests are
 * done and fails on, naming the class and the count. A class that is still stopping its loops when its last test returns is
 * waited for until the count comes back down, to a bound, never a fixed sleep.
 *
 * `quiche.poolOut.report` names a file that gets one line per class (runs out, direct memory reserved, direct memory used)
 * and, at the end of the run, the peak direct memory. `quiche.poolOut.sites` set to `true` also checks each test method and
 * names the methods that left runs out and the threads then alive. The pool offers no allocation hook, so the test method
 * and the size class of the runs are the finest site there is.
 *
 * A class that leaves something out is named in `pool-out-known.txt` with the most runs it may leave and why; that list only
 * shrinks, and nothing else is exempt: a class not on it may leave none, and a listed one may not leave more than it says.
 */
class PoolOutListener : TestExecutionListener {
    private val reportFile: File? = System.getProperty("quiche.poolOut.report")?.let(::File)
    private val violationsFile: File? = System.getProperty("quiche.poolOut.violations")?.let(::File)
    private val sites: Boolean = System.getProperty("quiche.poolOut.sites") == "true"

    private var classId: String? = null
    private var classBefore = 0
    private var classBeforeByClass: Map<String, Int> = emptyMap()
    private var methodBefore = 0
    private val methodLeaks = ArrayList<String>()

    private val peak = AtomicLong()

    /** Nanoseconds spent in this listener, and when the plan began: what the gate costs of the run. */
    private var spent = 0L
    private var waitedOnViolators = 0L
    private var planStart = 0L

    @Volatile private var sampling = true

    /** Only the task that names the files checks: the allocation and timing tasks share this class path and are left alone. */
    private val enabled: Boolean = violationsFile != null

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        if (!enabled) return
        planStart = System.nanoTime()
        warmUp()
        spent += System.nanoTime() - planStart
        Thread {
            while (sampling) {
                val now = directUsed()
                var seen = peak.get()
                while (now > seen && !peak.compareAndSet(seen, now)) seen = peak.get()
                try {
                    Thread.sleep(25)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }.apply {
            isDaemon = true
            name = "pool-out-peak-sampler"
        }.start()
    }

    /**
     * One connection before the first class: what the process takes once and keeps (the shared client loops' buffers, a lazily
     * built cache) is the process's, and is not charged to whichever class happens to run first.
     */
    private fun warmUp() {
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(10.seconds),
            )
        try {
            recordedBlocking {
                withEchoListener("127.0.0.1", platformTlsConfig(), options) { port ->
                    // Together, so the shared client loops, which a connection takes the least busy of, are each started.
                    coroutineScope {
                        List(WARM_UP_CONNECTIONS) { async { echoAcrossAMove("127.0.0.1", port, options, ::wildcardOf) } }.awaitAll()
                    }
                }
            }
            // The core's own client loops, which the connections of the core's tests share. Held open together, one more than
            // a dense placement puts on one loop, so every loop of the set starts, whichever placement the host uses.
            recordedBlocking {
                withCoreServer(options = coreTestOptions, onConnection = { }) { server ->
                    coroutineScope {
                        val connections = List(SHARED_LOOP_FILL) { async { connectCore(server.port).connection } }.awaitAll()
                        connections.forEach { it.close(QuicError.NoError) }
                        val notStarted = OnSetupLane.run { sharedSets() }.count { it.countsOfStarted().size < it.size }
                        if (notStarted > 0) report("WARM-UP left $notStarted shared loop sets with a loop not started")
                    }
                }
            }
            untilQuiet()
        } catch (e: Throwable) {
            report("WARM-UP failed, the first class that opens a connection is charged for what the process keeps: $e")
        }
    }

    override fun testPlanExecutionFinished(testPlan: TestPlan) {
        if (!enabled) return
        sampling = false
        val wall = (System.nanoTime() - planStart) / 1_000_000
        report("PEAK direct=${peak.get()} reserved=${reserved()}")
        val checkMs = spent / 1_000_000 - waitedOnViolators
        report(
            "GATE-COST ${"%.2f".format(100.0 * checkMs / wall)} % of the run's $wall ms is the check ($checkMs ms); " +
                "$waitedOnViolators ms more was spent waiting on classes that never gave their runs back",
        )
    }

    override fun executionStarted(testIdentifier: TestIdentifier) {
        if (!enabled) return
        val t0 = System.nanoTime()
        try {
            started(testIdentifier)
        } finally {
            spent += System.nanoTime() - t0
        }
    }

    override fun executionFinished(
        testIdentifier: TestIdentifier,
        testExecutionResult: TestExecutionResult,
    ) {
        if (!enabled) return
        val t0 = System.nanoTime()
        try {
            finished(testIdentifier)
        } finally {
            spent += System.nanoTime() - t0
        }
    }

    private fun started(testIdentifier: TestIdentifier) {
        if (classId == null && testIdentifier.isContainer && testIdentifier.source.orElse(null) is ClassSource) {
            classId = testIdentifier.uniqueId
            classBefore = outWithoutTheBank()
            classBeforeByClass = PoolRuns.outByClass()
            methodLeaks.clear()
        } else if (sites && testIdentifier.isTest) {
            methodBefore = PoolRuns.out()
        }
    }

    private fun finished(testIdentifier: TestIdentifier) {
        // Fixtures that took pooled runs for the test give them back with it (see FixtureGiveBack).
        if (testIdentifier.isTest) FixtureGiveBack.runAll()
        if (sites && testIdentifier.isTest) {
            val delta = PoolRuns.out() - methodBefore
            if (delta > 0) methodLeaks += "${testIdentifier.displayName} +$delta"
        }
        if (testIdentifier.uniqueId != classId) return
        classId = null
        val name = (testIdentifier.source.orElse(null) as ClassSource).className
        val settleStart = System.nanoTime()
        val after = settle(classBefore + (KNOWN[name]?.allowed ?: 0))
        val settledMs = (System.nanoTime() - settleStart) / 1_000_000
        // A class that never settles waited out the whole bound: that wait is its failing, not the cost of the check.
        if (settledMs * 1_000_000 >= settleNanos) waitedOnViolators += settledMs
        val grew =
            PoolRuns.outByClass().mapNotNull { (k, v) ->
                (v - classBeforeByClass.getValue(k)).takeIf { it != 0 }?.let { "$k ${if (it > 0) "+" else ""}$it" }
            }
        val line =
            "$name out=${after - classBefore} total=$after reserved=${reserved()} used=${directUsed()} by size class: $grew " +
                "settled in ${settledMs}ms"
        report(line)
        val grewBy = after - classBefore
        if (grewBy > 0) {
            val known = KNOWN[name]
            val detail =
                if (sites) {
                    "; methods: ${methodLeaks.joinToString()}; threads: ${aliveThreads()}"
                } else {
                    ""
                }
            if (known == null || grewBy > known.allowed) {
                val allowance = if (known == null) "" else " (known: up to ${known.allowed}, ${known.reason})"
                System.err.println("POOL-OUT VIOLATION $name began with $classBefore runs out and ended with $after$detail")
                violationsFile?.appendText(
                    "$name began with $classBefore runs out and ended with $after (+$grewBy) by size class: $grew$allowance$detail\n",
                )
            } else {
                report("KNOWN $name: +$grewBy of at most ${known.allowed}: ${known.reason}")
            }
        } else if (name in KNOWN) {
            report("STALE? $name is listed in $KNOWN_FILE and left ${after - classBefore}: remove it if every lane says so")
        }
    }

    /**
     * The runs out, less the process's bank of idle read buffers ([IdleReadBank]): at most its slot count of buffers the library
     * keeps on purpose for the next stream's first read, whoever's connection parked them, which is a bound and not a hold.
     */
    private fun outWithoutTheBank(): Int {
        IdleReadBank.process.drain()
        return PoolRuns.out()
    }

    /** Waits, to a bound, until the count stops changing: the warm-up's loops that are still stopping have given their runs back. */
    private fun untilQuiet() {
        val bound = System.nanoTime() + settleNanos
        var last = PoolRuns.out()
        while (System.nanoTime() < bound) {
            Thread.sleep(25)
            val now = PoolRuns.out()
            if (now == last) return
            last = now
        }
    }

    /**
     * Waits, to a bound, for a class's loops that are still stopping to give their runs back, until no more than [allowed] are
     * out: a listed class within its allowance is not waited for, so only a class that fails waits out the bound.
     */
    private fun settle(allowed: Int): Int {
        var now = outWithoutTheBank()
        if (now <= allowed) return now
        val bound = System.nanoTime() + settleNanos
        while (now > allowed && System.nanoTime() < bound) {
            Thread.sleep(2)
            now = outWithoutTheBank()
        }
        return now
    }

    private fun aliveThreads(): String =
        Thread
            .getAllStackTraces()
            .keys
            .filter { !it.isDaemon || it.name.contains("loop", ignoreCase = true) }
            .map { it.name }
            .sorted()
            .joinToString(",", "[", "]")

    private fun report(line: String) {
        reportFile?.appendText(line + "\n")
    }

    /** The most a class that is still stopping its loops is waited for. */
    private val settleNanos: Long =
        (System.getProperty("quiche.poolOut.settle.seconds")?.toLongOrNull() ?: DEFAULT_SETTLE_SECONDS) * 1_000_000_000L

    private companion object {
        /** The connections the warm-up opens together. */
        const val WARM_UP_CONNECTIONS = 4

        /** The connections held together to start every shared client loop: one more than a loop takes in a dense placement. */
        val SHARED_LOOP_FILL: Int = LoopPlacing.DENSE_CAP.toInt() + 1

        /**
         * Seconds a class that is still stopping its loops is waited for, unless the run says otherwise. Wide, because only a
         * failing class waits it out: a slow machine must not turn a late return into a red.
         */
        const val DEFAULT_SETTLE_SECONDS = 60L

        /** Where the classes that still leave runs out are listed: `class<TAB>most runs<TAB>why`. */
        const val KNOWN_FILE = "pool-out-known.txt"

        /** What a listed class may leave out. A class that is not listed may leave none, and one listed may not leave more. */
        class Known(
            val allowed: Int,
            val reason: String,
        )

        val KNOWN: Map<String, Known> =
            PoolOutListener::class.java
                .getResourceAsStream("/$KNOWN_FILE")
                ?.bufferedReader()
                ?.readLines()
                .orEmpty()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .associate { line ->
                    val (name, allowed, reason) = line.split('\t', limit = 3)
                    name to Known(allowed.toInt(), reason)
                }

        private val directPool: BufferPoolMXBean? =
            ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).firstOrNull { it.name == "direct" }

        fun directUsed(): Long = directPool?.memoryUsed ?: -1

        /** What `java.nio.Bits` has reserved against `MaxDirectMemorySize`; -1 when the JDK does not let a test read it. */
        fun reserved(): Long =
            try {
                val f = Class.forName("java.nio.Bits").getDeclaredField("RESERVED_MEMORY")
                f.isAccessible = true
                (f.get(null) as AtomicLong).get()
            } catch (e: ReflectiveOperationException) {
                -1
            } catch (e: RuntimeException) {
                -1
            }
    }
}
