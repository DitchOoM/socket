@file:OptIn(InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoops
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

internal actual fun loopGuardDefault(): Boolean = jvmSetting("core.loop.guard", "CORE_LOOP_GUARD") == "on"

internal actual fun beginLoopWatch(onFound: (BlockedOnLoop) -> Unit): LoopWatch =
    JvmLoopWatch(onFound, ProcessLoopSampler.sampler).also { ProcessLoopSampler.add(it) }

/**
 * Who holds the monitor a sampled thread is blocked on. A thread the JVM lists as blocked but that names no object waits on a lock
 * of the JVM itself (resolving a class another thread is loading, say), which no code of ours can take; one that names an object
 * waits on a monitor some thread holds, and that thread's stack tells whether it holds it for work or for loading a class.
 */
internal sealed interface MonitorOwner {
    /** The thread is not blocked on a Java monitor, or the JVM names no object: a lock of the JVM itself. */
    data object NoJavaMonitor : MonitorOwner

    /**
     * The wait ended between the first look at the loop's thread and the read of the holder: the lock was held for an instant,
     * and nothing can say what for. A wait that lasts is seen again by a later look.
     */
    data object Released : MonitorOwner

    /** A Java monitor held by a thread whose stack is [frames] (empty where the holder is not known). */
    class Held(
        val frames: List<String>,
        val evidence: MonitorEvidence.Held = MonitorEvidence.Held("", "", emptyList()),
    ) : MonitorOwner
}

/** Frames of the JVM loading or initialising a class: a one-time cost of the runtime, not blocking work the code chose. */
private fun loadingAClass(frames: List<String>): Boolean =
    frames.any {
        it.startsWith("jdk.internal.loader.") || it.startsWith("java.lang.ClassLoader.") || it.endsWith(".<clinit>")
    }

/**
 * Whether the monitor is the JVM's own lock for initialising a class. HotSpot guards each class's initialisation with a monitor on
 * a zero-length `int[]` that no code of ours can name. A thread that is the first to use a class while another thread is the first
 * too is listed BLOCKED on an `[I` object for as long as the other holds it to start the initialisation (two threads that
 * initialise the same classes in step show it on JDK 21 and on 25). Both threads then stand at the same instruction, which has no
 * monitor of its own: the report of a loop that waited on such a lock showed two loops at the one `getstatic` that first used a
 * class. A lock on an `int[]` is not one the code under test took: the quiche memory fence and every other lock of ours are on the
 * object they guard.
 */
private fun classInitLock(monitor: MonitorOwner.Held): Boolean = monitor.evidence.lock.startsWith("[I@")

/** What one sample of a loop's thread means: the blocking call it is in, or null when it runs or waits in its poller. */
internal fun blockingCallOf(
    state: Thread.State,
    frames: List<String>,
    monitor: MonitorOwner,
): BlockingCall? {
    if (frames.isEmpty()) return null
    if (frames.any(::isPollerFrame)) return null
    // Named, narrow exemption: the JVM loading a class (a monitor the first user of a class waits on) is a one-time cost of the
    // runtime, not blocking work the code chose.
    if (loadingAClass(frames)) return null
    // Likewise the coroutine debug probes' own table, the JDK seeding its random generator on first use, and kotlin-reflect building
    // its descriptors for a type the first time any code asks (`typeOf`, as kotlin.test's `assertIs` does): its locks (the storage
    // manager's, the module-data build's synchronized block) are the library's own, for the process, and two threads' first asks
    // meet on them once.
    if (frames.any {
            it.startsWith(
                "kotlinx.coroutines.debug.internal.",
            ) ||
                it.startsWith("sun.security.provider.AbstractDrbg.") ||
                it.startsWith("kotlin.reflect.jvm.internal.")
        }
    ) {
        return null
    }
    // A hold the fixture said it puts on the loop on purpose: the stack itself says so, whatever the look's timing.
    if (frames.any { it.startsWith("com.ditchoom.testkit.flight.LoopGuardKt.holdingALoopOnPurpose") }) return null
    return when {
        frames.any { it.startsWith("java.lang.Thread.sleep") } -> BlockingCall.Sleep
        frames.any { it.startsWith("kotlinx.coroutines.BlockingCoroutine.joinBlocking") } -> BlockingCall.RunBlocking
        frames.any { it.startsWith("java.lang.Object.wait") || it.startsWith("java.lang.Thread.join") } -> BlockingCall.Wait
        // A monitor the runtime's own code holds for an instant (the coroutine scheduler creating a worker, the JDK seeding a
        // generator) is not a lock the code under test chose; one taken in the code's own frames is.
        // The frame that waits is the code's own, and the monitor is a Java one held by a thread that is not loading a class: the
        // JVM resolving a class another thread is loading shows as BLOCKED in the resolving frame, with the class loader's lock held.
        state == Thread.State.BLOCKED &&
            !waitsInTheRuntimesOwnWork(frames) &&
            monitor is MonitorOwner.Held &&
            !loadingAClass(monitor.frames) &&
            !classInitLock(monitor) ->
            BlockingCall.Monitor
        frames.any { it.startsWith("sun.nio.ch.NioSocketImpl.") || it.startsWith("java.net.SocketInputStream.socketRead0") } ->
            if (frames.any { it.endsWith(".read") || it.endsWith(".accept") || it.endsWith(".park") }) BlockingCall.BlockingRead else null
        // A read of a file or a pipe that has to wait for its bytes: the thread is RUNNABLE in the read's native frame.
        state == Thread.State.RUNNABLE && frames.any(::isBlockingFileRead) -> BlockingCall.BlockingRead
        (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) &&
            frames.any { it.startsWith("java.util.concurrent.locks.LockSupport.park") || it.contains("Unsafe.park") } -> BlockingCall.Park
        else -> null
    }
}

/** A frame of a poller: the one place a loop's thread waits. */
private fun isPollerFrame(frame: String): Boolean =
    frame.contains("Poller") ||
        frame.startsWith("sun.nio.ch.SelectorImpl.") ||
        frame.startsWith("sun.nio.ch.EPoll") ||
        frame.startsWith("sun.nio.ch.KQueue") ||
        frame.startsWith("sun.nio.ch.WEPoll") ||
        frame.startsWith("sun.nio.ch.WindowsSelectorImpl")

internal class JvmLoopWatch(
    private val onFound: (BlockedOnLoop) -> Unit,
    /** The sampler this watch is listed with, and leaves at its [end]. */
    private val sampler: LoopSampler,
) : LoopWatch {
    private val seen = CopyOnWriteArrayList<BlockedOnLoop>()
    private val reported =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet<String>()

    fun sighted(block: BlockedOnLoop) {
        if (LoopGuardLifts.active) return
        // One report per loop and place: a loop stuck in one call is one finding, not one per look. The place is the first frame of
        // the code under test, not the innermost frame: a thread parked in `runBlocking` shows a different JDK frame on top from one
        // look to the next (park, parkNanos), and each was a report of its own (two entries for one loop on a Windows runner).
        val place = block.stack.firstOrNull { !runtimeOwnedLine(it) } ?: block.stack.firstOrNull()
        if (!reported.add(block.loop + "|" + block.call + "|" + place)) return
        seen += block
        onFound(block)
    }

    override fun found(): List<BlockedOnLoop> = seen.toList()

    override fun end(): List<BlockedOnLoop> {
        sampler.remove(this)
        return found()
    }
}

/** The process's sampler and the one thread that looks with it, while any test is watching. */
internal object ProcessLoopSampler {
    val sampler = LoopSampler()

    @Volatile private var thread: Thread? = null

    /** How often it looks: a look reads the stacks of the loops' threads only. */
    private const val EVERY_NANOS = 2_000_000L

    @Synchronized
    fun add(watch: JvmLoopWatch) {
        sampler.list(watch)
        if (thread == null) {
            thread = Thread(::run, "core-loop-guard").apply { isDaemon = true }.also { it.start() }
        }
        LockSupport.unpark(thread)
    }

    private fun run() {
        while (true) {
            if (sampler.watchesNobody()) {
                LockSupport.park()
                continue
            }
            LockSupport.parkNanos(EVERY_NANOS)
            sampler.sampleOnce()
        }
    }
}

/**
 * Looks at the loops' threads and tells its watches. The process has one, looked with by [ProcessLoopSampler]'s thread. A test that
 * forces an order inside a look makes its own, with its steps, and looks with it on the test's thread: no look of the process's
 * thread runs a test's step or tells a test's watch.
 */
internal class LoopSampler(
    /** Runs between the look at a blocked loop and the read of the monitor's holder: a test forces the holder to move on here. */
    private val betweenReads: () -> Unit = {},
    /** Runs after a look has read every loop's stack and before it tells the watches: a test forces a watch to begin here. */
    private val afterRead: (LoopSampler) -> Unit = {},
) {
    /**
     * Replaced whole, never changed: a look reads one list, whatever a test's end does to it meanwhile.
     * (A copy of a shared mutable list asks for its size and then for its elements; a watch removed between the two threw on the
     * sampler's thread and ended it, and every later test of the process ran without a guard.)
     */
    private val watches = AtomicReference<List<JvmLoopWatch>>(emptyList())
    private val ids = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val threads = ManagementFactory.getThreadMXBean()

    /** Lists [watch]: every look that begins from now tells it. */
    fun list(watch: JvmLoopWatch) {
        watches.updateAndGet { it + watch }
    }

    fun remove(watch: JvmLoopWatch) {
        watches.updateAndGet { it - watch }
    }

    fun watchesNobody(): Boolean = watches.get().isEmpty()

    /**
     * One look at the loops, its sightings told to the watches that were listed before it read a stack. A watch listed later (the
     * next test's, begun while this look was between reading and telling) is not told: the stack is from before it began, perhaps
     * of a loop the previous test was still ending, and a guard cancelled by it would never see its own loop.
     */
    internal fun sampleOnce() {
        val watching = watches.get()
        look { block -> for (watch in watching) watch.sighted(block) }
    }

    internal fun look(seen: (BlockedOnLoop) -> Unit) {
        val names = LateLoops.running().map { it.name }
        if (names.isEmpty()) return
        val idsNow = LongArray(names.size)
        var count = 0
        val byId = HashMap<Long, String>()
        for (name in names) {
            val id = ids[name] ?: threadIdOf(name)?.also { ids[name] = it } ?: continue
            idsNow[count++] = id
            byId[id] = name
        }
        if (count == 0) return
        val found = ArrayList<BlockedOnLoop>()
        val taken = idsNow.copyOf(count)
        val infos = threads.getThreadInfo(taken, DEPTH)
        for ((index, info) in infos.withIndex()) {
            if (info == null) {
                // The thread ended: a loop of the same name later is another thread.
                ids.values.remove(taken[index])
                continue
            }
            // className.method, without the module prefix StackTraceElement.toString adds (`java.base/`): the rules read names.
            val named = info.stackTrace.map { it.className + "." + it.methodName }
            val monitor = monitorOf(info)
            val call = blockingCallOf(info.threadState, named, monitor) ?: continue
            val block =
                BlockedOnLoop(byId[info.threadId] ?: info.threadName, call, info.stackTrace.map { it.toString() }, evidenceOf(monitor))
            found += block
        }
        afterRead(this)
        found.forEach(seen)
    }

    private fun monitorOf(info: java.lang.management.ThreadInfo): MonitorOwner {
        val lock = info.lockInfo?.toString() ?: return MonitorOwner.NoJavaMonitor
        val owner = info.lockOwnerId
        if (owner <
            0
        ) {
            // The JVM names no holder (a j.u.c lock whose holder is not a platform thread, or one released as it looked): every other
            // thread's top frames at this moment are the evidence, so whoever held `System.out` or the lock is on the page.
            val named = "none named (owner ${info.lockOwnerName}); every other thread at that moment follows"
            return MonitorOwner.Held(emptyList(), MonitorEvidence.Held(lock, named, othersAt(info.threadId)))
        }
        betweenReads()
        // One read of both threads: the JVM takes every stack of a call at one safepoint, so the holder's stack is what it was
        // while the loop's thread waited. Read apart, a holder that took the lock to load a class has gone back to its own work
        // by the time its stack is read, and the wait looks like a lock held for work.
        val both = threads.getThreadInfo(longArrayOf(info.threadId, owner), HOLDER_DEPTH)
        val waiting = both[0]
        val holder = both[1]
        if (waiting == null ||
            holder == null ||
            waiting.threadState != Thread.State.BLOCKED ||
            waiting.lockInfo?.toString() != lock ||
            waiting.lockOwnerId != owner
        ) {
            return MonitorOwner.Released
        }
        return MonitorOwner.Held(
            holder.stackTrace.map { it.className + "." + it.methodName },
            MonitorEvidence.Held(lock, holder.threadName, holder.stackTrace.take(REPORTED_FRAMES).map { it.toString() }),
        )
    }

    /** The other live threads, each as its name, its state and its top frames on one line (at most [OTHERS_LIMIT] threads). */
    private fun othersAt(except: Long): List<String> =
        threads
            .dumpAllThreads(false, false, OTHER_DEPTH)
            .filter { it.threadId != except }
            .take(OTHERS_LIMIT)
            .map { thread -> "\"${thread.threadName}\" ${thread.threadState}: " + topFramesOf(thread) }

    private fun topFramesOf(thread: java.lang.management.ThreadInfo): String =
        thread.stackTrace.take(OTHER_DEPTH).joinToString(" <- ") { it.className.substringAfterLast('.') + "." + it.methodName }

    private fun evidenceOf(monitor: MonitorOwner): MonitorEvidence =
        when (monitor) {
            MonitorOwner.NoJavaMonitor -> MonitorEvidence.Unknown
            MonitorOwner.Released -> MonitorEvidence.Unknown
            is MonitorOwner.Held -> monitor.evidence
        }

    /**
     * The id of the loop's thread. The coroutine debug probes append ` @coroutine#<n>` to the name of a thread while it runs a
     * coroutine, so a loop first looked for while its thread runs one is not found by its plain name: its renamed thread is the
     * same thread. The id is kept from the first sighting, so the name is only read once per loop.
     */
    private fun threadIdOf(name: String): Long? =
        Thread
            .getAllStackTraces()
            .keys
            .firstOrNull { it.name == name || it.name.startsWith("$name @coroutine#") }
            ?.id
}

/** The JDK's file reads: a read waits in the native frame for the bytes, as a blocking socket read does. */
private fun isBlockingFileRead(frame: String): Boolean =
    frame.startsWith("java.io.FileInputStream.read") ||
        frame.startsWith("java.io.RandomAccessFile.read") ||
        frame.startsWith("sun.nio.ch.FileChannelImpl.read") ||
        frame.startsWith("sun.nio.ch.FileDispatcherImpl.read")

/**
 * Whether a BLOCKED thread waits in the work the runtime does for itself, which no code under test chose. The decision is by the
 * first frame that belongs to neither the JDK nor the coroutine library: a monitor taken in the JDK's own frames on behalf of the
 * application (a `PrintStream` another thread is writing to) is the application's wait, and its first such frame is not empty. These
 * named runtime waits stay allowed, each for the reason given:
 *  - the coroutine library's own frames on top: its scheduler takes a monitor for an instant to create a worker;
 *  - method handles and lambdas linking for the first time (`java.lang.invoke.`): a one-time cost of the first use of a call site.
 *  - the coroutine library reading the stack of an exception it copies ([copyingAnException]).
 * (Class loading, class initialisation, the debug probes' table, the DRBG seed and kotlin-reflect's descriptors are named in
 * [blockingCallOf] and [classInitLock].)
 */
private fun waitsInTheRuntimesOwnWork(frames: List<String>): Boolean {
    if (frames.first().startsWith("kotlinx.coroutines.")) return true
    if (frames.any { it.startsWith("java.lang.invoke.") }) return true
    if (copyingAnException(frames)) return true
    return frames.none { !runtimeOwned(it) }
}

/**
 * Whether a thread is inside an exception's own reading of its stack, called by the coroutine library as it copies that exception for the
 * coroutine it resumes. The read takes the exception's monitor, and two coroutines ended by one cause are resumed with one exception. The
 * library copies only where assertions or its debug mode are on, as in tests; a program that ships never waits here.
 */
private fun copyingAnException(frames: List<String>): Boolean =
    frames.first().startsWith("java.lang.Throwable.") &&
        frames
            .firstOrNull {
                !it.startsWith(
                    "java.lang.Throwable.",
                )
            }.orEmpty()
            .startsWith("kotlinx.coroutines.internal.StackTraceRecoveryKt.")

/** A line of `StackTraceElement.toString` (`java.base/java.lang.Thread.sleep(Thread.java:509)`, `app//x.Y.z(Y.kt:1)`) of the runtime. */
private fun runtimeOwnedLine(line: String): Boolean = runtimeOwned(line.substringAfter('/').substringAfter('/').ifEmpty { line })

private const val DEPTH = 40

/** A holder inside class loading can be deep in the loader's own recursion: read far, report the top. */
private const val HOLDER_DEPTH = 200
private const val REPORTED_FRAMES = 25
private const val OTHERS_LIMIT = 80
private const val OTHER_DEPTH = 10

private fun runtimeOwned(frame: String): Boolean =
    frame.startsWith("kotlinx.coroutines.") || frame.startsWith("java.") || frame.startsWith("jdk.") || frame.startsWith("sun.")
