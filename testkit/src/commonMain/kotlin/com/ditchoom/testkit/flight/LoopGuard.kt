package com.ditchoom.testkit.flight

import com.ditchoom.outcome.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndDecrement
import kotlin.concurrent.atomics.fetchAndIncrement

/**
 * The kind of blocking call found on a loop's thread. A loop thread waits in exactly one place, its poller; anything else
 * that parks it stalls every connection the loop serves.
 */
sealed interface BlockingCall {
    /** `Thread.sleep`. */
    data object Sleep : BlockingCall

    /** `Object.wait` or `Thread.join`. */
    data object Wait : BlockingCall

    /** `runBlocking`: the loop waits for a coroutine that may need the loop to finish. */
    data object RunBlocking : BlockingCall

    /** A latch, future, semaphore or lock that parked the thread: a lock held across an await shows up here. */
    data object Park : BlockingCall

    /** Contended `synchronized`: another thread holds the monitor, possibly across a suspension. */
    data object Monitor : BlockingCall

    /** A blocking socket read or accept (not the non-blocking channel read a loop makes once the poller said ready). */
    data object BlockingRead : BlockingCall
}

/** The monitor a sampled thread waited on, where the platform could tell: what it is and what its holder was doing. */
sealed interface MonitorEvidence {
    /** The platform names no monitor (not blocked on one, or a lock of the runtime itself). */
    data object Unknown : MonitorEvidence

    /** [lock] is the monitor's `lockInfo`; [holder] the thread that held it (its name, or a note when the JVM named none); [holderStack] its top frames. */
    @Value
    class Held(
        val lock: String,
        val holder: String,
        val holderStack: List<String>,
    ) : MonitorEvidence
}

/** One sighting of [call] on the thread of [loop]: [stack] is that thread's stack, innermost frame first. */
class BlockedOnLoop(
    val loop: String,
    val call: BlockingCall,
    val stack: List<String>,
    val monitor: MonitorEvidence = MonitorEvidence.Unknown,
) {
    override fun toString(): String =
        "loop thread \"$loop\" was blocked in $call\n" + stack.joinToString("\n") { "    at $it" } +
            when (monitor) {
                MonitorEvidence.Unknown -> ""
                is MonitorEvidence.Held ->
                    "\n  waiting on lock ${monitor.lock}, held by thread ${monitor.holder}\n" +
                        monitor.holderStack.joinToString("\n") {
                            (if (monitor.holder.startsWith("none named")) "    thread " else "    holder at ") +
                                it
                        }
            }
}

/** Blocking work ran on a loop's thread: [found], each with the loop's name and the stack where it waited. */
class LoopBlockingError(
    val found: List<BlockedOnLoop>,
) : AssertionError(
        "blocking work on a loop's thread (a loop only waits in its poller; hand blocking work to a worker):\n" +
            found.joinToString("\n"),
    )

/**
 * A test's watch over the threads of the running loops (the library lists them: `LateLoops.running()`), told of the first
 * sighting of blocking work on one. Where the platform cannot look at another thread's stack, it sees nothing.
 */
internal interface LoopWatch {
    /** What was seen so far. */
    fun found(): List<BlockedOnLoop>

    /** Stops looking; answers everything seen. */
    fun end(): List<BlockedOnLoop>
}

/** Starts a watch; [onFound] is told, on the watch's own thread, of each sighting. Never the loop's thread. */
internal expect fun beginLoopWatch(onFound: (BlockedOnLoop) -> Unit): LoopWatch

/** Whether tests are guarded without asking: `core.loop.guard=on` (or `CORE_LOOP_GUARD=on`), which this repository's build sets. */
internal expect fun loopGuardDefault(): Boolean

/** A watch that sees nothing: JS has no blocking calls on its one thread, and Kotlin/Native cannot read another thread's stack. */
internal object NoLoopWatch : LoopWatch {
    override fun found(): List<BlockedOnLoop> = emptyList()

    override fun end(): List<BlockedOnLoop> = emptyList()
}

/**
 * A guard that was lifted for a stretch of a test (see [unguardedLoops]).
 *
 * A look reads a loop's stack first and tells its watches after, so "was the guard lifted" is a question about the moment of the
 * read, which the tell cannot answer by looking again: a lift that ended in between would let a stack read under the lift through.
 * [moves] counts every lift and restore; a look that finds the guard lifted at either end, or [moves] changed across it, drops what
 * it read ([steady]).
 */
@OptIn(ExperimentalAtomicApi::class)
internal object LoopGuardLifts {
    private val lifted = AtomicInt(0)
    private val moved = AtomicInt(0)

    fun lift() {
        lifted.fetchAndIncrement()
        moved.fetchAndIncrement()
    }

    fun restore() {
        moved.fetchAndIncrement()
        lifted.fetchAndDecrement()
    }

    val active: Boolean get() = lifted.load() > 0

    /** How many times the guard was lifted or restored so far. */
    fun moves(): Int = moved.load()

    /** Whether the guard stood unlifted from the time [moves] read [since] until now: what a look read in between may be told. */
    fun steady(since: Int): Boolean = !active && moves() == since
}

/**
 * Runs [body] and fails with [LoopBlockingError] as soon as code of its own blocks a loop's thread: a `Thread.sleep`, an
 * `Object.wait`, a `runBlocking`, a latch or lock that parks, a contended monitor, a blocking socket read. The failure names
 * the loop and carries the stack where it waited; [body] is cancelled at once, so the test fails there and does not hang
 * somewhere else. Opt-in for a consumer's test; this repository's own tests run guarded without asking (`core.loop.guard`).
 *
 * Seen by looking at the loops' threads, so a block shorter than a look (a few milliseconds) can be missed; a block that
 * hangs a test is not. On Android a contended `synchronized` is not seen: the runtime names no monitor to an app. Kotlin/Native
 * and JS see nothing, and [body] just runs: the one cannot read another thread's stack, the other has no blocking calls.
 */
suspend fun <T> guardLoops(body: suspend () -> T): T {
    var result: Result<T>? = null
    var found: List<BlockedOnLoop> = emptyList()
    try {
        coroutineScope {
            val scope = this
            val watch =
                beginLoopWatch { _ ->
                    scope.coroutineContext[kotlinx.coroutines.Job]?.cancel(CancellationException("a loop's thread is blocked"))
                }
            // cancellation-ok: the test's own answer, which what is cancelled becomes too
            val run = launch { result = runCatching { body() } }
            try {
                run.join()
            } finally {
                found = watch.end()
            }
        }
    } catch (cancelled: CancellationException) {
        if (found.isEmpty()) throw cancelled
    }
    if (found.isNotEmpty()) throw LoopBlockingError(found)
    return result!!.getOrThrow()
}

/**
 * Runs [body] with the guard lifted, for the one test that blocks a loop on purpose (it proves what the library does about a
 * blocked loop). [why] is said where the test is read, nowhere else.
 */
suspend fun <T> unguardedLoops(
    @Suppress("UNUSED_PARAMETER") why: String,
    body: suspend () -> T,
): T {
    LoopGuardLifts.lift()
    try {
        return body()
    } finally {
        LoopGuardLifts.restore()
    }
}

/**
 * Runs [body] (a hold a test fixture puts on a loop's own thread to force an order: a latch the loop waits on inside a wrapped
 * socket, say) with the guard lifted, so the fixture says where it blocks a loop on purpose and the rest of the test stays
 * guarded. [why] is said where the fixture is read, nowhere else.
 */
fun <T> holdingALoopOnPurpose(
    @Suppress("UNUSED_PARAMETER") why: String,
    body: () -> T,
): T {
    LoopGuardLifts.lift()
    try {
        return body()
    } finally {
        LoopGuardLifts.restore()
    }
}
