@file:OptIn(InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopGauge
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds

/**
 * Blocking work on a loop's thread fails the test, with the loop's name and the stack where it waited, instead of hanging
 * somewhere else. The loop here is a thread the library would list ([LateLoops.register]) that a test makes block in each call.
 */
class LoopGuardTests {
    @Test
    fun aLoopThatSleepsOnItsThreadFailsTheTestWithItsNameAndStack() =
        blockedBy("Thread.sleep", BlockingCall.Sleep) { Thread.sleep(600_000) }

    @Test
    fun aLoopThatWaitsOnALatchFailsTheTest() =
        blockedBy("latch", BlockingCall.Park) {
            CountDownLatch(1).await()
        }

    @Test
    fun aLoopThatRunsBlockingFailsTheTest() = blockedBy("runBlocking", BlockingCall.RunBlocking) { runBlocking { awaitCancellation() } }

    @Test
    fun aLoopThatWaitsOnAMonitorAnotherThreadHoldsFailsTheTest() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val monitor = Any()
        val holder =
            Thread {
                synchronized(monitor) {
                    held.countDown()
                    release.await()
                }
            }.apply { isDaemon = true }
        holder.start()
        held.await()
        blockedBy("monitor", BlockingCall.Monitor, letGo = release::countDown) { synchronized(monitor) { } }
    }

    /**
     * The laptop red: a loop BLOCKED in its own frame while another thread took a lock to load a class, which that thread had let
     * go and gone back to its own work by the time its stack was read. The holder is read together with the waiting thread, so a
     * lock let go in between is not a lock held for work. Forced here: the holder is released between the two looks.
     */
    @Test
    fun aMonitorLetGoBetweenTheLookAndTheReadOfItsHolderIsNotBlockingWork() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val acquired = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val monitor = Any()
        val holder =
            Thread {
                synchronized(monitor) {
                    held.countDown()
                    release.await()
                }
                idle.await()
            }.apply { isDaemon = true }
        holder.start()
        held.await()
        val (loop, ticket) = loopThread("released-loop") { synchronized(monitor) { acquired.countDown() } }
        loop.start()
        val seen = java.util.concurrent.CopyOnWriteArrayList<BlockedOnLoop>()
        try {
            // Wait until the loop's thread is parked on the monitor, so the first look finds it BLOCKED.
            while (loop.state != Thread.State.BLOCKED) Thread.onSpinWait()
            val sampler =
                LoopSampler(betweenReads = {
                    release.countDown()
                    acquired.await()
                })
            sampler.look { seen += it }
            assertEquals(emptyList(), seen.filter { it.loop == "released-loop" }.map { it.toString() })
        } finally {
            release.countDown()
            idle.countDown()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    /**
     * The JDK 21 red: a look read a loop's blocked stack while the previous test's watch was ending, and told the next test's watch
     * (begun after the read) of it, so that test's guard cancelled its body on a sighting of a loop that was not its own and never
     * saw its loop. A stack read before a watch began is not that watch's sighting. Forced: the watch begins between read and tell.
     */
    @Test
    fun aWatchBegunAfterALoopsStackWasReadIsNotToldOfThatStack() {
        val gate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val (loop, ticket) =
            loopThread("stale-loop") {
                gate.countDown()
                release.await()
            }
        loop.start()
        // The test's own sampler: the process's thread looks with another, so the only look that can tell the late watch is the one made here.
        val late = java.util.concurrent.CopyOnWriteArrayList<JvmLoopWatch>()
        val sampler = LoopSampler(afterRead = { own -> late += JvmLoopWatch({}, own).also { own.list(it) } })
        try {
            assertTrue(gate.await(10, TimeUnit.SECONDS))
            while (loop.state != Thread.State.WAITING) Thread.onSpinWait()
            sampler.sampleOnce()
            assertEquals(emptyList(), late.single().found().map { it.toString() })
        } finally {
            release.countDown()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    /**
     * CI run 14's red: the process's sampler thread was still looking (the test before had just ended its watch) and told a watch
     * this class had listed for a look of its own. A test's sampler and the process's are two: a look of the process's thread, made
     * after the test's watch was listed and seen here by its own watch's sighting of the same loop, tells the test's watch nothing.
     */
    @Test
    fun aLookOfTheProcessesSamplerTellsNoWatchOfATestsOwnSampler() {
        val gate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val (loop, ticket) =
            loopThread("two-samplers-loop") {
                gate.countDown()
                release.await()
            }
        loop.start()
        val own = LoopSampler()
        val mine = JvmLoopWatch({}, own).also { own.list(it) }
        val processLooked = CountDownLatch(1)
        val ofTheProcess = beginLoopWatch { if (it.loop == "two-samplers-loop") processLooked.countDown() }
        try {
            gate.await()
            // No bound of its own: the process's sampler looks every two milliseconds while a watch is listed.
            processLooked.await()
            assertEquals(emptyList(), mine.found().map { it.toString() })
            // The test's own look does tell it: the watch was listed, and only the other sampler's looks passed it by.
            own.sampleOnce()
            assertEquals(listOf("two-samplers-loop"), mine.found().map { it.loop })
        } finally {
            ofTheProcess.end()
            release.countDown()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    @Test
    fun aMonitorHeldForWorkIsReportedWithItsLockAndHolderStack() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val monitor = Any()
        val holder =
            Thread({
                synchronized(monitor) {
                    held.countDown()
                    release.await()
                }
            }, "the-holder").apply { isDaemon = true }
        holder.start()
        held.await()
        val (loop, ticket) = loopThread("held-loop") { synchronized(monitor) { } }
        loop.start()
        val seen = java.util.concurrent.CopyOnWriteArrayList<BlockedOnLoop>()
        try {
            while (loop.state != Thread.State.BLOCKED) Thread.onSpinWait()
            LoopSampler().look { seen += it }
            val text = seen.single { it.loop == "held-loop" }.toString()
            assertTrue(text.contains("held by thread the-holder"), text)
            assertTrue(text.contains("waiting on lock java.lang.Object@"), text)
            assertTrue(text.contains("java.util.concurrent.CountDownLatch.await"), text)
        } finally {
            release.countDown()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    @Test
    fun aLoopWaitingInItsPollerIsIdleNotBlocked() {
        val poll = listOf("java.lang.Thread.sleep(Thread.java)", "com.ditchoom.io.loop.SelectorPoller.await(SelectorPoller.kt:40)")
        assertNull(blockingCallOf(Thread.State.TIMED_WAITING, poll, MonitorOwner.NoJavaMonitor))
        assertNull(
            blockingCallOf(
                Thread.State.RUNNABLE,
                listOf("sun.nio.ch.KQueue.poll(Native Method)", "x.Loop.run"),
                MonitorOwner.NoJavaMonitor,
            ),
        )
        assertNull(blockingCallOf(Thread.State.RUNNABLE, listOf("x.Loop.run"), MonitorOwner.NoJavaMonitor))
    }

    @Test
    fun theJvmLoadingAClassIsNotBlockingWork() {
        val loading = listOf("jdk.internal.loader.BuiltinClassLoader.loadClassOrNull", "java.lang.ClassLoader.loadClass", "x.Loop.run")
        assertNull(blockingCallOf(Thread.State.BLOCKED, loading, MonitorOwner.Held(emptyList())))
        assertEquals(
            BlockingCall.Monitor,
            blockingCallOf(
                Thread.State.BLOCKED,
                listOf("x.Cache.get", "x.Loop.run"),
                MonitorOwner.Held(listOf("x.Cache.fill", "x.Other.run")),
            ),
        )
    }

    /**
     * The sighting that failed two laptop runs: a loop thread BLOCKED in its own frame with no frame above it, because the JVM was
     * resolving a class another thread was loading. The holder of that lock is inside the class loader; a holder doing work is not.
     */
    @Test
    fun aMonitorHeldByAThreadLoadingAClassIsNotBlockingWorkAndOneHeldForWorkIs() {
        val resolving = listOf("x.PublicStreams.incoming", "x.Loop.run")
        val loader = listOf("java.lang.ClassLoader.loadClass", "jdk.internal.loader.ClassLoaders.loadClass", "x.Worker.run")
        assertNull(blockingCallOf(Thread.State.BLOCKED, resolving, MonitorOwner.Held(loader)))
        assertNull(blockingCallOf(Thread.State.BLOCKED, resolving, MonitorOwner.Held(listOf("x.Holder.<clinit>", "x.Worker.run"))))
        assertEquals(BlockingCall.Monitor, blockingCallOf(Thread.State.BLOCKED, resolving, MonitorOwner.Held(listOf("x.Worker.run"))))
        assertEquals(BlockingCall.Monitor, blockingCallOf(Thread.State.BLOCKED, resolving, MonitorOwner.Held(emptyList())))
    }

    /**
     * The sighting that failed the webtransport datagram test on JDK 21: two loops BLOCKED at the same `getstatic` (the first use of
     * a class) on a lock `[I@..`, the JVM's own lock for initialising a class, held by the other loop. The same frames waiting on a lock
     * that is an object of ours are blocking work.
     */
    @Test
    fun aWaitOnTheJvmsClassInitialisationLockIsNotBlockingWorkAndOneOnAnObjectOfOursIs() {
        val firstUse = listOf("x.StreamHandlers.invokeSuspend", "x.Loop.run")
        val initLock = MonitorOwner.Held(firstUse, MonitorEvidence.Held("[I@142ffc0f", "quic-core-server", firstUse))
        val ours = MonitorOwner.Held(firstUse, MonitorEvidence.Held("java.lang.Object@142ffc0f", "quic-core-server", firstUse))
        assertNull(blockingCallOf(Thread.State.BLOCKED, firstUse, initLock))
        assertEquals(BlockingCall.Monitor, blockingCallOf(Thread.State.BLOCKED, firstUse, ours))
    }

    @Test
    fun aBlockedThreadThatNamesNoJavaMonitorWaitsOnAJvmLockNotOnOneOfOurs() {
        assertNull(blockingCallOf(Thread.State.BLOCKED, listOf("x.PublicStreams.incoming", "x.Loop.run"), MonitorOwner.NoJavaMonitor))
    }

    /** The other laptop red: a fixture's latch on the loop, caught only when a look fell inside the hold. The stack says it is on purpose. */
    @Test
    fun aHoldTheFixtureSaysItPutsOnTheLoopIsNotBlockingWorkWhateverTheLooksTiming() {
        val held =
            listOf(
                "jdk.internal.misc.Unsafe.park",
                "java.util.concurrent.locks.LockSupport.parkNanos",
                "java.util.concurrent.CountDownLatch.await",
                "x.Fixture.run",
                "com.ditchoom.testkit.flight.LoopGuardKt.holdingALoopOnPurpose",
                "x.Loop.run",
            )
        assertNull(blockingCallOf(Thread.State.TIMED_WAITING, held, MonitorOwner.NoJavaMonitor))
        assertEquals(
            BlockingCall.Park,
            blockingCallOf(Thread.State.TIMED_WAITING, held - held[4], MonitorOwner.NoJavaMonitor),
        )
    }

    /**
     * The malloc-check red: two loops' first `typeOf` (kotlin.test's `assertIs` in a stream block) met on kotlin-reflect's storage lock,
     * and one parked in it. That lock is the library's own one-time cost; a lock taken in our frames is not exempt.
     */
    @Test
    fun kotlinReflectBuildingItsFirstDescriptorIsNotBlockingWork() {
        val lock =
            listOf(
                "jdk.internal.misc.Unsafe.park",
                "java.util.concurrent.locks.ReentrantLock.lock",
                "kotlin.reflect.jvm.internal.impl.storage.LockBasedStorageManager\$LockBasedLazyValue.invoke",
                "kotlin.jvm.internal.Reflection.typeOf",
                "x.Block.run",
                "x.Loop.run",
            )
        assertNull(blockingCallOf(Thread.State.WAITING, lock, MonitorOwner.NoJavaMonitor))
        assertEquals(
            BlockingCall.Park,
            blockingCallOf(Thread.State.WAITING, lock.filterNot { it.startsWith("kotlin.reflect") }, MonitorOwner.NoJavaMonitor),
        )
    }

    /** The second malloc-check red: the same first `typeOf`, met on the module-data build's synchronized block, not the storage lock. */
    @Test
    fun kotlinReflectBuildingItsModuleDataIsNotBlockingWork() {
        val monitor =
            listOf(
                "kotlin.reflect.jvm.internal.impl.load.kotlin.DeserializationComponentsForJava\$Companion.createModuleData",
                "kotlin.reflect.jvm.internal.ClassValueCache.get",
                "kotlin.jvm.internal.Reflection.typeOf",
                "x.Block.run",
                "x.Loop.run",
            )
        val holder = MonitorOwner.Held(listOf("kotlin.reflect.jvm.internal.ClassValueCache.get", "x.OtherLoop.run"))
        assertNull(blockingCallOf(Thread.State.BLOCKED, monitor, holder))
        assertEquals(
            BlockingCall.Monitor,
            blockingCallOf(
                Thread.State.BLOCKED,
                monitor.filterNot { it.startsWith("kotlin.reflect") }.let { listOf("x.Own.sync") + it },
                holder,
            ),
        )
    }

    /**
     * CI run 5: one cancellation ended two coroutines, one on the server's loop, and both were resumed with the same exception. Where
     * assertions or the debug mode are on, the coroutine library copies such an exception to add the resumer's stack, and reading its
     * stack takes the exception's own monitor. A program that ships runs none of that, and no code under test chose the lock; a
     * monitor of an exception taken outside that copying is still a lock like any other.
     */
    @Test
    fun theCoroutineLibraryCopyingOneExceptionOnTwoThreadsIsNotBlockingWork() {
        val copying =
            listOf(
                "java.lang.Throwable.getOurStackTrace",
                "java.lang.Throwable.getStackTrace",
                "kotlinx.coroutines.internal.StackTraceRecoveryKt.createFinalException",
                "kotlinx.coroutines.internal.StackTraceRecoveryKt.recoverFromStackFrame",
                "kotlinx.coroutines.DispatchedTask.run",
                "x.OpGuardKt.poolContained",
                "x.Loop.run",
            )
        val holder = MonitorOwner.Held(copying.take(5) + "kotlinx.coroutines.scheduling.CoroutineScheduler.runSafely")
        assertNull(blockingCallOf(Thread.State.BLOCKED, copying, holder))
        val reading = copying.filterNot { it.startsWith("kotlinx.coroutines.internal.") }
        assertEquals(BlockingCall.Monitor, blockingCallOf(Thread.State.BLOCKED, reading, holder))
        val lockOfOurs = listOf("x.Table.read") + copying.drop(2)
        assertEquals(BlockingCall.Monitor, blockingCallOf(Thread.State.BLOCKED, lockOfOurs, holder))
    }

    @Test
    fun aLiftedGuardLetsAnIntendedBlockPass() {
        val release = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val (loop, ticket) =
            loopThread("lifted-loop") {
                gate.countDown()
                release.await()
            }
        try {
            runBlocking {
                guardLoops {
                    unguardedLoops("this test blocks a loop on purpose") {
                        loop.start()
                        assertTrue(gate.await(10, TimeUnit.SECONDS))
                        // Parked and listed while the guard is lifted. The loop leaves its block inside the lift: a thread released but not yet
                        // running again still stands in its park, and a look made after the lift would find it there.
                        release.countDown()
                        loop.join(10_000)
                        assertFalse(loop.isAlive, "the loop left its block inside the lift")
                    }
                }
            }
        } finally {
            release.countDown()
            ticket.stopped()
        }
    }

    /**
     * The Windows red of CI run 52267767192: a look read a loop's parked stack while the test had the guard lifted, the lift ended, and
     * the look then told its watch, which found the guard back on and reported the block. Forced: the lift ends between read and tell.
     */
    @Test
    fun aStackReadWhileTheGuardWasLiftedIsNotToldAfterTheLiftEnded() {
        val release = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val (loop, ticket) =
            loopThread("lifted-read-loop") {
                parked.countDown()
                release.await()
            }
        loop.start()
        var lifted = false
        val own = LoopSampler(afterRead = { if (lifted) LoopGuardLifts.restore().also { lifted = false } })
        val watch = JvmLoopWatch({}, own).also { own.list(it) }
        try {
            parked.await()
            while (loop.state != Thread.State.WAITING) Thread.onSpinWait()
            LoopGuardLifts.lift()
            lifted = true
            own.sampleOnce()
            assertEquals(emptyList(), watch.found().map { it.toString() })
            // The same look with the guard never lifted does find it: the sampler is not blind.
            own.sampleOnce()
            assertEquals(listOf("lifted-read-loop"), watch.found().map { it.loop })
        } finally {
            if (lifted) LoopGuardLifts.restore()
            release.countDown()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    /** The other order: the lift begins between the read and the tell. The stack was read in a moment the guard changed; it is not told. */
    @Test
    fun aStackReadAcrossTheStartOfALiftIsNotTold() {
        val release = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val (loop, ticket) =
            loopThread("lift-begins-loop") {
                parked.countDown()
                release.await()
            }
        loop.start()
        var lifts = 0
        val own = LoopSampler(afterRead = { if (lifts == 0) LoopGuardLifts.lift().also { lifts++ } })
        val watch = JvmLoopWatch({}, own).also { own.list(it) }
        try {
            parked.await()
            while (loop.state != Thread.State.WAITING) Thread.onSpinWait()
            own.sampleOnce()
            assertEquals(emptyList(), watch.found().map { it.toString() })
        } finally {
            repeat(lifts) { LoopGuardLifts.restore() }
            release.countDown()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    // ---- every kind of block, planted on a loop thread, must be seen on every JDK ------------------------------------------------

    /** A `ReentrantLock` another thread holds: the lock of a JDK 21 `PrintStream`, the CI failure. */
    @Test
    fun aLoopWaitingOnAReentrantLockAnotherThreadHoldsFailsTheTest() {
        val lock =
            java.util.concurrent.locks
                .ReentrantLock()
        val release = CountDownLatch(1)
        val held = CountDownLatch(1)
        Thread({
            lock.lock()
            held.countDown()
            release.await()
            lock.unlock()
        }).apply { isDaemon = true }.start()
        held.await()
        blockedBy("reentrant", BlockingCall.Park, letGo = release::countDown) { lock.lock() }
    }

    /** A park made by the JDK's own code on the application's behalf (a future's `get`), nothing of ours above it but the loop. */
    @Test
    fun aLoopWaitingOnAFutureFailsTheTest() =
        blockedBy("future", BlockingCall.Park) {
            java.util.concurrent
                .CompletableFuture<Unit>()
                .get()
        }

    /** `LockSupport.park` called directly. */
    @Test
    fun aLoopThatParksItselfFailsTheTest() =
        blockedBy("park", BlockingCall.Park) {
            java.util.concurrent.locks.LockSupport
                .park()
        }

    /** A monitor taken in the JDK's own frames: a `PrintStream` (a monitor on JDK 25's `System.out`, a lock on 21) another thread is writing to. */
    @Test
    fun aLoopPrintingToAStreamAnotherThreadIsWritingToFailsTheTest() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val out =
            java.io.PrintStream(
                object : java.io.OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        held.countDown()
                        release.await()
                    }
                },
                true,
            )
        Thread({ out.println("the other writer") }).apply { isDaemon = true }.start()
        held.await()
        blockedBy("print", null, letGo = release::countDown) { out.println("the loop's line") }
    }

    /** A blocking read of a file that has nothing to give (a named pipe), which is blocking file I/O. */
    @Test
    fun aLoopReadingAPipeFailsTheTest() {
        val dir =
            java.nio.file.Files
                .createTempDirectory("loop-guard-pipe")
        val fifo = dir.resolve("pipe")
        val made = ProcessBuilder("mkfifo", fifo.toString()).start().waitFor()
        org.junit.Assume.assumeTrue("mkfifo is not here", made == 0)
        // Opened for reading and writing, which does not wait for a peer, and read: a pipe with nothing in it never returns.
        try {
            // A read of a pipe is not interruptible: the loop ends when a byte arrives, so the test does not wait for its join bound.
            blockedBy(
                "file-read",
                BlockingCall.BlockingRead,
                letGo = {
                    java.io
                        .File(fifo.toString())
                        .outputStream()
                        .use { it.write(1) }
                },
            ) {
                java.io.RandomAccessFile(fifo.toFile(), "rw").use { it.read() }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** The loop's thread renamed while it runs a coroutine (the debug probes do that): it is the same thread. */
    @Test
    fun aLoopWhoseThreadWasRenamedIsStillWatched() {
        val name = "renamed-loop"
        val release = CountDownLatch(1)
        val (thread, ticket) =
            loopThread(name) {
                Thread.currentThread().name = "$name @coroutine#1081"
                release.await()
            }
        thread.start()
        try {
            val failure = assertFailsWith<LoopBlockingError> { runBlocking { withTimeout(bound) { guardLoops { awaitCancellation() } } } }
            assertEquals(BlockingCall.Park, failure.found.single { it.loop == name }.call)
        } finally {
            thread.interrupt()
            release.countDown()
            thread.join(30_000)
            ticket.stopped()
        }
    }

    /** A thread parked in one call shows a different JDK frame on top from one look to the next: still one finding. */
    @Test
    fun aLoopStuckInOneCallIsOneFindingWhateverJdkFrameIsOnTop() {
        val watch = JvmLoopWatch({}, LoopSampler())
        val code = "app//x.Loop.run(Loop.kt:7)"
        watch.sighted(
            BlockedOnLoop("l", BlockingCall.RunBlocking, listOf("java.base@21.0.13/jdk.internal.misc.Unsafe.park(Native Method)", code)),
        )
        watch.sighted(
            BlockedOnLoop(
                "l",
                BlockingCall.RunBlocking,
                listOf("java.base@21.0.13/java.util.concurrent.locks.LockSupport.parkNanos(LockSupport.java:408)", code),
            ),
        )
        assertEquals(1, watch.found().size, watch.found().toString())
        watch.sighted(
            BlockedOnLoop(
                "l",
                BlockingCall.RunBlocking,
                listOf("java.base@21.0.13/jdk.internal.misc.Unsafe.park(Native Method)", "app//x.Other.run(Other.kt:1)"),
            ),
        )
        assertEquals(2, watch.found().size, "another place of the code is another finding")
    }

    /**
     * The Windows red: one look read the loop's thread while `runBlocking` still ran its coroutine, the next one while it waited, and
     * the guard told the one call twice. Forced: one look in the coroutine, one once the thread waits.
     */
    @Test
    fun aRunBlockingSeenInItsCoroutineAndThenWaitingIsOneFinding() {
        val running = AtomicBoolean()
        val waits = AtomicBoolean()
        val (loop, ticket) =
            loopThread("run-blocking-loop") {
                runBlocking {
                    running.set(true)
                    while (!waits.get()) Thread.onSpinWait()
                    awaitCancellation()
                }
            }
        val sampler = LoopSampler()
        val watch = JvmLoopWatch({}, sampler).also { sampler.list(it) }
        val found = { watch.found().filter { it.loop == "run-blocking-loop" } }
        loop.start()
        try {
            while (!running.get()) Thread.onSpinWait()
            sampler.sampleOnce()
            assertEquals(listOf<BlockingCall>(BlockingCall.RunBlocking), found().map { it.call }, "seen in its coroutine")
            waits.set(true)
            while (loop.state != Thread.State.WAITING && loop.state != Thread.State.TIMED_WAITING) Thread.onSpinWait()
            sampler.sampleOnce()
            assertEquals(1, found().size, "one call is one finding: ${found()}")
        } finally {
            waits.set(true)
            loop.interrupt()
            loop.join(30_000)
            ticket.stopped()
        }
    }

    /** A block the guard does not see ends the test at this bound, as a failure, and never hangs it. */
    private val bound = 30.seconds

    private fun blockedBy(
        what: String,
        expected: BlockingCall?,
        letGo: () -> Unit = {},
        block: () -> Unit,
    ) {
        val name = "red-loop-$what"
        val (thread, ticket) = loopThread(name, block)
        thread.start()
        try {
            val failure = assertFailsWith<LoopBlockingError> { runBlocking { withTimeout(bound) { guardLoops { awaitCancellation() } } } }
            val seen =
                failure.found
                    .filter { it.loop == name }
                    .also {
                        assertEquals(
                            1,
                            it.size,
                            "one finding for the loop: ${failure.found}",
                        )
                    }.single()
            if (expected != null) assertEquals(expected, seen.call, "what $what was seen as")
            assertTrue(failure.message!!.contains(name), "the failure names the loop")
            assertTrue(seen.stack.isNotEmpty(), "the failure carries the stack")
        } finally {
            // The blocked call ends (a sleep, a latch and runBlocking are interruptible; the monitor is let go by its holder), so no
            // thread and no coroutine of this test outlives it for the next test to find.
            thread.interrupt()
            letGo()
            thread.join(30_000)
            ticket.stopped()
        }
    }

    private fun loopThread(
        name: String,
        block: () -> Unit,
    ): Pair<Thread, com.ditchoom.io.GaugeTicket> {
        val thread = Thread({ runCatching { block() } }, name).apply { isDaemon = true }
        val ticket =
            LateLoops.register(
                object : LoopGauge {
                    override val name: String = name

                    override fun passRunningFor(): Duration = ZERO

                    override fun passes(): Long = 0
                },
            )
        return thread to ticket
    }
}
