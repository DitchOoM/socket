package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.edge.IdleReadBank
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.edge.PoolRuns
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.withCoreServer
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.LoopPlacing
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.loop.Placement
import com.ditchoom.quic.quiche.echoAcrossAMove
import com.ditchoom.quic.quiche.wildcardOf
import com.ditchoom.quic.quiche.withEchoListener
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Guards the direct memory the test JVM holds. A run of the process's I/O pool ([PoolRuns]) taken and not given back pins its
 * whole slab until the process exits, and on JDK 21 the test JVM's direct memory is capped, so a class that leaves a great many
 * out is the `OutOfMemoryError` of a class that runs after it.
 *
 * The listener reads the pool's runs out when a class starts and again when it ends. A class that ends with more than
 * [CLASS_LIMIT] runs above where it began, and a run that ends with any run out above its resident ones ([EndOfRun]) is written to the file
 * named by `quiche.poolOut.violations`, which `:quic-quiche:jvmTest` reads when the tests are done and fails on. A class over its
 * limit is waited for until its loops have stopped and the count is back under it, to a bound, never a fixed sleep; a class under
 * it is not waited for, so a green run costs no waiting.
 *
 * Two bounds, for two questions. A class may end with at most [CLASS_LIMIT] runs above where it began: the guard against the kind
 * of class that ran a JDK 21 test JVM out of direct memory (1,297 to 28,535 runs left), named in the report with its count. The
 * run as a whole may end with no run out above the resident ones ([EndOfRun], exact, zero): what the started shared client loops hold for
 * themselves (counted by loop, [LoopResidents]) is named in the report as resident by design, and every run above it is a
 * retention by a class, with the stack that took it in the traced run's `pool-out-at-end` file. The strict gate for the library's
 * own connections is `EndingsGiveRunsBackTests`, which fails on one run kept per
 * connection.
 *
 * Beside the pool's runs a class is asked for the native memory it leaves, at most [NATIVE_LIMIT] bytes: what its rigs made with
 * [nativeBytes] and did not free ([RigNatives], on every JDK), and by how much the JVM's own count of direct memory grew. That count has the
 * memory of a shared arena on JDK 21 only (since JDK 22 a leak of it fails nothing and only grows), so there it also sees what a test
 * allocated by hand; what the collector frees is collected before a class is told off.
 *
 * What the count leaves out: the bank of idle read buffers ([IdleReadBank]) and the copy slots the process's shared client loops made on use
 * ([PoolRuns.sharedLoopCopyRuns]). A loop keeps those for its life, at most [com.ditchoom.quic.quiche.core.conn.LoopMemory.COPY_CAP] of
 * them, so that a burst of datagrams never allocates twice: they are the loop's, not a connection's, and a class that makes a burst
 * on a shared loop grows them and nothing gives them back. A class that left runs says, with its count, where the new runs sit and
 * how many copy slots the loops keep.
 *
 * `quiche.poolOut.report` names a file that gets one line per class (runs out, direct memory reserved, direct memory used)
 * and, at the end of the run, the peak direct memory. `quiche.poolOut.sites` set to `true` also checks each test method and
 * names the methods that left runs out and the threads then alive. The pool offers no allocation hook, so the test method
 * and the size class of the runs are the finest site there is.
 */
class PoolOutListener : TestExecutionListener {
    private val reportFile: File? = System.getProperty("quiche.poolOut.report")?.let(::File)
    private val violationsFile: File? = System.getProperty("quiche.poolOut.violations")?.let(::File)
    private val sites: Boolean = System.getProperty("quiche.poolOut.sites") == "true"

    private var classId: String? = null
    private var classBefore = 0
    private var classBeforeByClass: Map<String, Int> = emptyMap()
    private var methodBefore = 0
    private var threadsBefore = ""
    private var loopsBefore = ""
    private var runsBefore: Set<String> = emptySet()
    private var directBefore = 0L
    private val methodLeaks = ArrayList<String>()

    private val peak = AtomicLong()

    /**
     * The runs one started shared client loop holds for itself, by the datagram class of its set, read once by the warm-up as the change in
     * the pool's count when a set's loops start. What the process holds for the loops it has started is resident by design
     * ([LoopResidents.of]), whatever started them and whenever: a class that starts a loop is not charged for it, and a warm-up whose
     * connections did not finish changes nothing in what a class is judged by.
     */
    private val residents = LoopResidents()

    /** Nanoseconds spent in this listener, and when the plan began: what the gate costs of the run. */
    private var spent = 0L
    private var waitedOnViolators = 0L
    private var planStart = 0L

    @Volatile private var sampling = true

    /** Only the task that names the files checks: the allocation and timing tasks share this class path and are left alone. */
    private val enabled: Boolean = violationsFile != null

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        // The leak kit settles each test; what the fixtures hold goes back first, whichever listener the platform calls first.
        com.ditchoom.leakkit.LeakKitHooks.fixturesGiveBack = { FixtureGiveBack.runAll() }
        com.ditchoom.leakkit.LeakKitHooks.keptOnPurpose =
            {
                mapOf(
                    "idle read bank (IdleRead.kt, at most ${IdleReadBank.SLOTS} runs)" to IdleReadBank.process.held(),
                    "shared loops' copy slots made on use (LoopMemory, at most ${LoopMemory.COPY_CAP} a loop)" to
                        PoolRuns.sharedLoopCopyRuns().values.sum(),
                )
            }
        // Where only the kit judges (jvmSimTest, jvmDiagTest), the shared loops are started too: the first test would be charged for them.
        if (!enabled && System.getProperty("leakkit.dir") != null) warmUp()
        if (!enabled) return
        planStart = System.nanoTime()
        warmUp()
        val now = reading()
        report(
            "RESIDENT ${now.resident} runs out after the warm-up, by design (the started shared loops' own buffers, $residents a loop): " +
                PoolRuns.describe(),
        )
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
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
        try {
            // The loops' own memory is measured first, on a pool that holds nothing else: no connection is there to take or give back a run.
            startEveryClassOfShared()
            val ledgers = Ledgers()
            recordedBlocking(ledgers) {
                withEchoListener("127.0.0.1", platformTlsConfig(), options) { port ->
                    // Together, so the shared client loops, which a connection takes the least busy of, are each started.
                    coroutineScope {
                        List(WARM_UP_CONNECTIONS) { async { echoAcrossAMove("127.0.0.1", port, options, ::wildcardOf) } }.awaitAll()
                    }
                }
            }
            // The core's own client loops, which the connections of the core's tests share. Held open together, one more than
            // a dense placement puts on one loop, so every loop of the set starts, whichever placement the host uses.
            recordedBlocking(ledgers) {
                withCoreServer(realClock, options = coreTestOptions, onConnection = { }) { server ->
                    coroutineScope {
                        val connections =
                            List(
                                SHARED_LOOP_FILL,
                            ) { async { connectCore(realClock, server.port, loops = realClock.loops).connection } }.awaitAll()
                        connections.forEach { it.close(QuicError.NoError) }
                        val notStarted = OnSetupLane.run { sharedSets() }.count { it.countsOfStarted().size < it.size }
                        if (notStarted > 0) report("WARM-UP left $notStarted shared loop sets with a loop not started")
                    }
                }
            }
            // A connection starts the loops of the set its path's datagram class names: loopback the jumbo set, a path of an
            // Ethernet frame the standard one. A class whose set the warm-up did not start is started by the first test to
            // dial such a path, and its loops stay parked on their buffers for the process's life: they are counted by the loop (see
            // [perLoop]), so a class that starts one is not charged for it, and the loops are started above, before any connection.
            // A connection gives its runs back in its release, on its loop, after the call that closed it returned: counted before that, they would
            // pass for the process's own, and the end of the run would forgive as many runs that a class left.
            val released = recordedBlocking { withTimeoutOrNull(RELEASE_BOUND) { ledgers.conns.unreleased.first { it == 0 } } }
            if (released == null) report("WARM-UP left ${ledgers.conns.unreleased.value} connections not released after $RELEASE_BOUND")
            untilQuiet()
        } catch (e: Throwable) {
            report("WARM-UP failed, the first class that opens a connection is charged for what the process keeps: $e")
        }
    }

    /**
     * Starts every loop of the process's shared set of each datagram class: placed on [SHARED_LOOP_FILL] times, then given back. What the
     * pool's count rises by, for the loops that started, is the loop's own memory of that class ([LoopResidents]): the loops of one set make the same memory.
     */
    private fun startEveryClassOfShared() {
        for (datagrams in DatagramClass.entries) {
            val runsBefore = outWithoutTheBank()
            val startedBefore = PoolRuns.startedLoopsByClass().getOrDefault(datagrams, 0)
            recordedBlocking { startSharedSet(datagrams) }
            val started = PoolRuns.startedLoopsByClass().getOrDefault(datagrams, 0) - startedBefore
            val taken = outWithoutTheBank() - runsBefore
            if (started == 0) continue
            if (taken % started != 0) {
                report("WARM-UP: $started loops of the $datagrams set took $taken runs, which is no whole number a loop")
            }
            residents.measured(datagrams, taken / started)
        }
    }

    private suspend fun startSharedSet(datagrams: DatagramClass) {
        OnSetupLane.run {
            val set = loopsFor(Loops.Shared, datagrams)
            val placed = List(SHARED_LOOP_FILL) { set.place(BufferPool.io, quicheApi) }
            // The receive slab a set makes for its clients is made by the first connection on it and held for the set's life.
            placed.forEach { (it as? Placement.Placed)?.running?.slabs?.slab() }
            placed.forEach { (it as? Placement.Placed)?.running?.loop?.seatGivenBack() }
            val notStarted = set.size - set.countsOfStarted().size
            if (notStarted > 0) {
                report("WARM-UP left $notStarted loops of the $datagrams shared set not started: ${placed.map { it::class.simpleName }}")
            }
        }
    }

    /** The runs out without the bank, and the loops' own among them, read as one: a loop that started between the two reads is read again. */
    private class Reading(
        val out: Int,
        val resident: Int,
    ) {
        /** What classes hold: the runs out less the loops' own. */
        val above: Int get() = out - resident
    }

    private fun reading(): Reading {
        IdleReadBank.process.drain()
        return PoolRuns.consistently(changes = PoolRuns::changesOfEverything) {
            val started = PoolRuns.startedLoopsByClass()
            Reading(PoolRuns.out(), residents.of(started))
        }
    }

    override fun testPlanExecutionFinished(testPlan: TestPlan) {
        if (!enabled) return
        sampling = false
        val wall = (System.nanoTime() - planStart) / 1_000_000
        report("PEAK direct=${peak.get()} reserved=${reserved()}")
        val last = settle(EndOfRun.ALLOWED_EXCESS)
        val total = last.out
        report("TOTAL runs out at the end: $total by size class: ${PoolRuns.describe()}")
        val end = EndOfRun.judge(last.resident, total)
        report(end.line(PoolRuns.sharedLoopCopyRuns().values.sum()))
        if (end is EndOfRun.Retained) {
            violationsFile?.appendText("${end.line(PoolRuns.sharedLoopCopyRuns().values.sum())}; by size class: ${PoolRuns.describe()}\n")
        }
        // A traced run (the tap on for the whole run) names every run still out at the end by the place that took it, in a file under
        // jvm-logs that is written here, whatever the total: the runs that classes left, grouped by take site with the classes in
        // which they were taken.
        if (PoolTap.enabled) {
            System.getProperty("quiche.currentTest")?.let(::File)?.let { dir ->
                dir.mkdirs()
                File(dir, "pool-out-at-end-${ProcessHandle.current().pid()}.txt")
                    .writeText(PoolTap.holders("(the end of the run)", maxGroups = END_GROUPS, classesShown = END_CLASSES_SHOWN))
            }
        }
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
            PoolOutEvidence.currentClass = (testIdentifier.source.orElse(null) as ClassSource).className
            classBefore = reading().above
            classBeforeByClass = PoolRuns.outByClass()
            if (sites) threadsBefore = aliveThreads()
            runsBefore = PoolOutEvidence.outRuns()
            RigNatives.watch()
            directBefore = directUsed()
            if (sites) loopsBefore = sharedLoops()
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
        var after = settle(classBefore + CLASS_LIMIT).above
        // A traced run names the holders of what a class leaves: wait a short bound for the runs that are only closing, so what is named is held.
        if ((PoolTap.enabled || sites) && after > classBefore) after = settleTo(classBefore, sitesSettleNanos)
        val settledMs = (System.nanoTime() - settleStart) / 1_000_000
        // A class that never settles waited out the whole bound: that wait is its failing, not the cost of the check.
        if (settledMs * 1_000_000 >= settleNanos) {
            waitedOnViolators += settledMs
        } else if (PoolTap.enabled || sites) {
            waitedOnViolators += settledMs
        }
        val grew =
            PoolRuns.outByClass().mapNotNull { (k, v) ->
                (v - classBeforeByClass.getValue(k)).takeIf { it != 0 }?.let { "$k ${if (it > 0) "+" else ""}$it" }
            }
        val line =
            "$name out=${after - classBefore} total=$after reserved=${reserved()} used=${directUsed()} by size class: $grew " +
                "settled in ${settledMs}ms"
        report(line)
        val rigs = RigNatives.left()
        val direct = directLeft()
        report("NATIVE $name left ${rigs.bytes} bytes in ${rigs.buffers} buffers of its rigs, direct memory grew by $direct bytes")
        if (rigs.bytes > NATIVE_LIMIT || direct > NATIVE_LIMIT) {
            violationsFile?.appendText(
                "$name left native memory nobody frees, over $NATIVE_LIMIT bytes: " +
                    "${rigs.bytes} bytes in ${rigs.buffers} buffers of its rigs " +
                    "(nativeBytes), direct memory grew by $direct bytes\n",
            )
        }
        val grewBy = after - classBefore
        val sitesDetail =
            if (sites) "; methods: ${methodLeaks.joinToString()}; threads before: $threadsBefore; after: ${aliveThreads()}" else ""
        // What a class that left runs says about them, from the pool's slabs: where the new runs sit, and what the shared loops keep
        // for their own (left out of the count above). With -PpoolTapJar the stack that took each run still out follows.
        val loopsNote = if (sites && grewBy > 0) "\nSHARED LOOPS before: $loopsBefore after: ${sharedLoops()}" else ""
        val evidence =
            if (grewBy > 0) {
                "\nRUNS NEWLY OUT: ${PoolOutEvidence.describeNew(
                    runsBefore,
                )}; shared loops' copy slots (not counted): ${PoolRuns.sharedLoopCopyRuns()}"
            } else {
                ""
            }
        val tapNote = if (PoolTap.enabled && grewBy > 0) "\n" + PoolTap.holders(name) else ""
        val detail = sitesDetail + loopsNote + evidence + tapNote
        if (grewBy > CLASS_LIMIT) {
            System.err.println(
                "POOL-OUT VIOLATION $name began with $classBefore runs out and ended with $after by size class: $grew$detail",
            )
            violationsFile?.appendText(
                "$name began with $classBefore runs out and ended with $after (+$grewBy, over $CLASS_LIMIT) by size class: $grew$detail\n",
            )
        } else if (grewBy > 0) {
            report("LEFT $name +$grewBy by size class: $grew$detail")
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
     * Waits, to a bound, for a class's loops that are still stopping to give their runs back, until no more than [allowed] runs are
     * out above the started loops' own: a listed class within its allowance is not waited for, so only a class that fails waits out the bound.
     */
    private fun settle(allowed: Int): Reading {
        var now = reading()
        if (now.above <= allowed) return now
        val bound = System.nanoTime() + settleNanos
        while (now.above > allowed && System.nanoTime() < bound) {
            Thread.sleep(2)
            now = reading()
        }
        return now
    }

    /** By how much the class made the direct memory grow; over the limit the collector's own is given back first, waited for to a bound. */
    private fun directLeft(): Long {
        fun grewBy() = directUsed() - directBefore
        if (grewBy() <= NATIVE_LIMIT) return grewBy()
        return downTo(NATIVE_LIMIT, settleNanos) {
            System.gc()
            grewBy()
        }
    }

    /** The process's shared client loops, one entry per started loop: what a replaced or restarted loop changes between two reads. */
    private fun sharedLoops(): String =
        try {
            recordedBlocking {
                OnSetupLane.run { sharedSets() }.joinToString(" ") { set ->
                    "${set.datagrams}[${set.countsOfStarted().joinToString(",") { Integer.toHexString(System.identityHashCode(it)) }}]"
                }
            }
        } catch (e: Throwable) {
            "unreadable: $e"
        }

    /** Waits, to [boundNanos], until no more than [allowed] runs are out; answers the count then. */
    private fun settleTo(
        allowed: Int,
        boundNanos: Long,
    ): Int = downTo(allowed.toLong(), boundNanos) { reading().above.toLong() }.toInt()

    /** Reads until no more than [allowed] is left or [boundNanos] have passed; answers the last reading. */
    private fun downTo(
        allowed: Long,
        boundNanos: Long,
        read: () -> Long,
    ): Long {
        val bound = System.nanoTime() + boundNanos
        var now = read()
        while (now > allowed && System.nanoTime() < bound) {
            Thread.sleep(25)
            now = read()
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

    /** How long a class run with `-PpoolOutSites` or `-PpoolTapJar` is waited for to give its runs back, so what is named is held and the time to return is read. */
    private val sitesSettleNanos: Long =
        (System.getProperty("quiche.poolOut.sites.seconds")?.toLongOrNull() ?: DEFAULT_SITES_SETTLE_SECONDS) * 1_000_000_000L

    /** The most a class that is still stopping its loops is waited for. */
    private val settleNanos: Long =
        (System.getProperty("quiche.poolOut.settle.seconds")?.toLongOrNull() ?: DEFAULT_SETTLE_SECONDS) * 1_000_000_000L

    companion object {
        /** The connections the warm-up opens together. */
        const val WARM_UP_CONNECTIONS = 4

        /** Only a release that never comes reaches it. */
        val RELEASE_BOUND = 30.seconds

        /** The connections held together to start every shared client loop: one more than a loop takes in a dense placement. */
        val SHARED_LOOP_FILL: Int = LoopPlacing.DENSE_CAP.toInt() + 1

        /**
         * Seconds a class that is still stopping its loops is waited for, unless the run says otherwise. Wide, because only a
         * failing class waits it out: a slow machine must not turn a late return into a red.
         */
        const val DEFAULT_SETTLE_SECONDS = 60L

        /** Seconds a class run with `-PpoolOutSites` or `-PpoolTapJar` is waited for to give its runs back before the rest is named. */
        const val DEFAULT_SITES_SETTLE_SECONDS = 5L

        /** The most runs a class may leave out, whichever class: the kind of leftover that ran a JDK 21 test JVM out of direct memory. */
        private const val END_GROUPS = 2000
        private const val END_CLASSES_SHOWN = 40
        const val CLASS_LIMIT = 256

        /** The native bytes a class may leave: a test JVM on JDK 21 has 512 MiB for all its classes together. */
        const val NATIVE_LIMIT = 32L * 1024 * 1024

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
