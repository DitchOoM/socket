@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.PR_SET_PTRACER
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import com.ditchoom.io.loop.uring.linux.prctl
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.AF_UNIX
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.pipe
import platform.posix.pthread_self
import platform.posix.socketpair
import platform.posix.write
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Runs [test] on a ring of its own, and ends whatever it left on the ring: a test that failed waits for nothing. */
internal fun onAFreshRing(test: suspend CoroutineScope.() -> Unit) =
    runBlocking {
        val told = tellWhatIsStuck()
        try {
            IoUringManager.cleanup()
            try {
                test()
            } finally {
                IoUringManager.cleanup()
            }
        } finally {
            told.cancel()
            scripted.value = null
        }
    }

/** The engine and the scripted kernel of the test that runs, for [tellWhatIsStuck]; set by [withKernel]. */
internal val scripted = AtomicReference<Pair<IoUringEngine, ScriptedKernel>?>(null)

/**
 * A test that is still running after a minute says what its loop did last. It is told from another thread, because the test's own may be
 * the one that is stuck (a cleanup blocks it), and it ends nothing: the watchdog of the run takes the stacks after it.
 *
 * The lines go to stderr and to a file of the run's evidence (`hang/STUCK.<pid>.txt` under `CORE_FLIGHT_DIR`), because the watchdog ends
 * the process and the test report of a process that was ended holds no output. The process's loop is told twice, a second apart: a loop
 * that sleeps turns no more between the two, one that spins turns many times.
 */
private fun tellWhatIsStuck(): Job {
    allowStacksByAnyone()
    return CoroutineScope(Dispatchers.Default).launch {
        delay(stuckAfter)
        val process = IoUringManager.engine
        val turnsThen = process.loopTurns
        val scriptedThen = scripted.value
        val scriptedTurnsThen = scriptedThen?.first?.loopTurns ?: 0L
        delay(1.seconds)
        told(
            "STUCK: a ring test runs for $stuckAfter. The process's engine: ${standing(process)} " +
                "turned ${process.loopTurns - turnsThen} times in the last second",
        )
        told(process.recorder.describe(STEPS_TOLD))
        val (engine, kernel) = scriptedThen ?: return@launch
        told(
            "STUCK: the scripted engine: ${standing(engine)} turned ${engine.loopTurns - scriptedTurnsThen} times in the last second, " +
                "waits=${kernel.waitCalls.value} pauses=${kernel.pauses.size}\n  " +
                kernel.events.takeLast(EVENTS_TOLD).joinToString("\n  "),
        )
        told(engine.recorder.describe(STEPS_TOLD))
    }
}

private fun standing(engine: IoUringEngine): String =
    "state=${engine.pollerState} turns=${engine.loopTurns} asleep=${engine.pollerSleeping.value} " +
        "rings=${engine.ringsCreated.value}-${engine.ringsReleased.value} loopRunning=${engine.loopRunning}"

/** A line of evidence: to stderr, and to the run's hang folder, where the build uploads it. */
private fun told(line: String) {
    reportToStderr(line)
    val flight = getenv("CORE_FLIGHT_DIR")?.toKString() ?: return
    mkdir(flight, EVIDENCE_FOLDER_MODE.convert())
    val hang = "$flight/hang"
    mkdir(hang, EVIDENCE_FOLDER_MODE.convert())
    val file = fopen("$hang/STUCK.${getpid()}.txt", "a") ?: return
    fputs("$line\n", file)
    fclose(file)
}

private val allowed = AtomicInt(0)

/**
 * Lets any process of this user take the stacks of this one (`prctl(PR_SET_PTRACER, PR_SET_PTRACER_ANY)`). A kernel with `ptrace_scope` 1
 * (a CI runner's) lets a process trace only its own children, and the watchdog's gdb is the test's parent's child, not the test's. Once.
 */
private fun allowStacksByAnyone() {
    if (!allowed.compareAndSet(0, 1)) return
    prctl(PR_SET_PTRACER.toInt(), -1L)
}

/** After how long a ring test tells what is stuck: a minute, or what `RING_STUCK_AFTER_SECONDS` says (the self-test of the evidence). */
private val stuckAfter: Duration = getenv("RING_STUCK_AFTER_SECONDS")?.toKString()?.toLongOrNull()?.seconds ?: 60.seconds
private const val EVENTS_TOLD = 100
private const val STEPS_TOLD = 40
private const val EVIDENCE_FOLDER_MODE = 493 // 0755

/** Two descriptors made by [open], closed at the end. */
internal suspend fun <R> withEnds(
    open: (CPointer<IntVar>) -> Int,
    use: suspend (Int, Int) -> R,
): R =
    memScoped {
        val ends = allocArray<IntVar>(2)
        check(open(ends) == 0) { "no descriptors: errno=$errno" }
        try {
            use(ends[0], ends[1])
        } finally {
            close(ends[0])
            close(ends[1])
        }
    }

internal suspend fun <R> withSockets(use: suspend (Int, Int) -> R): R = withEnds({ socketpair(AF_UNIX, SOCK_STREAM, 0, it) }, use)

/** An operation that does nothing: once it ended, everything submitted before it is with the kernel. */
internal suspend fun nop(engine: IoUringEngine = IoUringManager.engine): Int =
    withTimeout(10.seconds) {
        engine.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
    }

/**
 * Runs [body] inline on the loop's thread and answers what it answered: its operation is a poll of an empty pipe, so the caller is
 * suspended for certain when the pipe becomes readable, and only the loop can resume it.
 */
internal suspend fun <T> onTheLoopsThread(
    engine: IoUringEngine = IoUringManager.engine,
    body: () -> T,
): T =
    memScoped {
        val ends = allocArray<IntVar>(2)
        check(pipe(ends) == 0) { "pipe() failed" }
        val answer = CompletableDeferred<T>()
        var loop = 0uL
        var here = 1uL
        CoroutineScope(Dispatchers.Unconfined).launch {
            engine.submitAndWait { sqe, _ ->
                loop = pthread_self()
                io_uring_prep_poll_add(sqe, ends[0], POLLIN.toUInt())
            }
            here = pthread_self()
            answer.complete(body())
        }
        check(write(ends[1], "x".cstr.ptr, 1uL) == 1L) { "write() to the pipe failed" }
        withTimeout(10.seconds) { answer.await() }.also {
            close(ends[0])
            close(ends[1])
            assertEquals(loop, here, "the caller was not resumed on the loop's thread")
        }
    }

/** Runs [test] on an engine of its own whose ring setup is [queueInit] (the real one is `IoUringManager.engine.queueInit`); the process's engine is not touched. */
internal suspend fun withQueueInit(
    queueInit: QueueInit,
    test: suspend (IoUringEngine) -> Unit,
) {
    val engine = IoUringEngine(RealRingKernel, queueInit)
    try {
        test(engine)
    } finally {
        engine.cleanup()
    }
}
