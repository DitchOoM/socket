package com.ditchoom.io

import com.ditchoom.outcome.Value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume

/** How work begun with [startOwed] ended. */
@InternalIoApi
sealed interface WorkEnd {
    /** It returned. */
    data object Returned : WorkEnd

    /** Its scope or its job was over before it began, or its dispatcher took no work: nothing of it ran. */
    data object NeverRan : WorkEnd

    /** It ended with a cancellation. */
    @Value
    class Cancelled(
        val by: CancellationException,
    ) : WorkEnd

    /** It threw, and so the scope hears of it too. */
    @Value
    class Threw(
        val thrown: Throwable,
    ) : WorkEnd
}

/**
 * Something owned that is given back by [drop], unless somebody else took it: any number of calls, one release. Sealed, so that every one is a
 * [TakeOnce], whose drop a cancellation does not stop.
 */
@InternalIoApi
sealed interface Droppable {
    /**
     * Releases it if it is still here, also for a caller that was cancelled. One that finds it dropped already returns at once: it is released
     * then, or being released by who dropped it.
     */
    suspend fun drop()
}

/**
 * Whether work begins in a job that is over before its first turn. There is no default, because either is a bug in the other's place. Ask who
 * else waits for this work: if the end alone can tell them, [WhileActive]; if only the work itself does, [Always].
 */
@InternalIoApi
enum class Begins {
    /**
     * It does not, and the end is [WorkEnd.NeverRan]. For a dial, a race, a goodbye, a watcher. In place of [Always], whoever the work was to
     * answer waits for ever.
     */
    WhileActive,

    /**
     * It does, and learns of the cancellation at its first wait. For work that was given something only it ends: a session's run, which ends
     * every call that waits on the session, or the handler of an accepted connection. In place of [WhileActive], work begun for nobody opens
     * what must be closed again.
     */
    Always,
}

/** Nothing to give back. */
@InternalIoApi
object HoldsNothing : Droppable {
    override suspend fun drop() = Unit
}

/**
 * Starts [work] in this scope and says its end once, whichever way it went: it returned, threw, was cancelled, or never ran because the scope
 * was over or the job was cancelled first. A plain `launch` says nothing in the last case, not even its `finally`.
 *
 * ```
 * scope.startOwed(begins = Begins.Always, work = { session.runOn(link) }) { how -> answer.complete(answerTo(how)) }
 * ```
 *
 * It never throws: a dispatcher that takes no work, such as a closed one, is one more way not to run, and the job is cancelled. The end is
 * said on [Dispatchers.Default] then, and so is the work that begins [Begins.Always].
 *
 * That holds for a dispatcher that refuses the work itself. A `limitedParallelism` view of a closed executor does not: the executor refuses
 * the view's worker, which carries no job, so kotlinx runs that worker on `Dispatchers.IO` and cancels nothing, and the work runs there
 * (`StartOwedOnAGoneDispatcherTest`). No type or cheap check sees that an executor behind a view is closed, so a dispatcher is closed only
 * after what runs on it, and on it through a view, has ended.
 *
 * One order has no answer: a dispatcher that is closed while the work already waits. On Kotlin/Native, or with a dispatcher that throws, whatever
 * wakes the work is refused, and it never goes on, as any coroutine there. So a dispatcher is closed after everything that runs on it has ended.
 *
 * [onEnd] runs on the work's own dispatcher and before the job completes, so whoever joined the job finds it done. It cannot suspend: what
 * must be waited for is what the work `holds`. A throw of the work reaches the scope as it does from a `launch`; so does one of [onEnd], which
 * must not throw.
 *
 * [begins] is a decision at every call: see [Begins]. [work] has no scope to start children in: work that needs them writes
 * `coroutineScope { }`, and is then over when they are.
 *
 * Inline: one coroutine and one object for both blocks, as a `launch` with a `finally` is, and at most 16 B more than that on the JVM
 * (`OwedAllocationTest`). A path that runs for each request uses [OwedWork], which costs exactly a `launch`.
 */
@InternalIoApi
inline fun CoroutineScope.startOwed(
    context: CoroutineContext = EmptyCoroutineContext,
    begins: Begins,
    crossinline work: suspend () -> Unit,
    crossinline onEnd: (how: WorkEnd) -> Unit,
): Job =
    launch(context, CoroutineStart.UNDISPATCHED) {
        if (handedToItsDispatcher()) {
            val how =
                if (begins == Begins.Always || currentCoroutineContext().isActive) {
                    try {
                        work()
                        WorkEnd.Returned
                    } catch (thrown: Throwable) {
                        endOf(thrown)
                    }
                } else {
                    WorkEnd.NeverRan
                }
            try {
                onEnd(how)
            } catch (late: Throwable) {
                throw how.raisedWith(late)
            }
            how.raise()
        } else {
            doneElsewhere { owe(HoldsNothing, begins, work, onEnd) }
        }
    }

/** [startOwed] for work that [holds] something: it is dropped before [onEnd] is told, and a drop that throws makes the end that throw. */
@InternalIoApi
inline fun CoroutineScope.startOwed(
    holds: Droppable,
    context: CoroutineContext = EmptyCoroutineContext,
    begins: Begins,
    crossinline work: suspend () -> Unit,
    crossinline onEnd: (how: WorkEnd) -> Unit,
): Job =
    launch(context, CoroutineStart.UNDISPATCHED) {
        if (handedToItsDispatcher()) {
            var how =
                if (begins == Begins.Always || currentCoroutineContext().isActive) {
                    try {
                        work()
                        WorkEnd.Returned
                    } catch (thrown: Throwable) {
                        endOf(thrown)
                    }
                } else {
                    WorkEnd.NeverRan
                }
            try {
                holds.drop()
            } catch (late: Throwable) {
                how = endOf(how.raisedWith(late))
            }
            try {
                onEnd(how)
            } catch (late: Throwable) {
                throw how.raisedWith(late)
            }
            how.raise()
        } else {
            doneElsewhere { owe(holds, begins, work, onEnd) }
        }
    }

/**
 * Moves the calling coroutine, which began on its starter's thread, to its own dispatcher, also when its job is over: true from there. False,
 * still on the starter's thread and with the job cancelled, when the dispatcher takes no work: a closed worker, a main dispatcher that is not
 * there. What is owed is then done on [Dispatchers.Default] by a child, because this coroutine cannot suspend any more: whatever wakes it is
 * refused too. On the JVM a closed executor does the same by itself, on `Dispatchers.IO`.
 */
@InternalIoApi
@PublishedApi
internal suspend fun handedToItsDispatcher(): Boolean =
    suspendCoroutineUninterceptedOrReturn { me ->
        try {
            // Not cancellable: a coroutine that is cancelled before its first turn still gets it.
            me.intercepted().resume(true)
            COROUTINE_SUSPENDED
        } catch (refused: Throwable) {
            me.context.cancel(CancellationException("Its dispatcher takes no work", refused))
            false
        }
    }

/** Runs [owed] as a child of the calling coroutine, whose dispatcher takes no work, on a thread that is there. */
@InternalIoApi
@PublishedApi
internal suspend fun doneElsewhere(owed: suspend () -> Unit) {
    @Suppress("ATOMIC_START") // the inside of startOwed itself: the job is already cancelled here and the owed work must still run
    val atomic = CoroutineStart.ATOMIC
    CoroutineScope(currentCoroutineContext()).launch(Dispatchers.Default, atomic) { owed() }
}

/** The body of a start, for a coroutine that is done elsewhere. The starts write it out: a call of this costs each of them 16 to 32 B. */
@InternalIoApi
@PublishedApi
internal suspend inline fun owe(
    holds: Droppable,
    begins: Begins,
    crossinline work: suspend () -> Unit,
    crossinline onEnd: (how: WorkEnd) -> Unit,
) {
    var how =
        if (begins == Begins.Always || currentCoroutineContext().isActive) {
            try {
                work()
                WorkEnd.Returned
            } catch (thrown: Throwable) {
                endOf(thrown)
            }
        } else {
            WorkEnd.NeverRan
        }
    try {
        holds.drop()
    } catch (late: Throwable) {
        how = endOf(how.raisedWith(late))
    }
    try {
        onEnd(how)
    } catch (late: Throwable) {
        throw how.raisedWith(late)
    }
    how.raise()
}

/** Work that is an object its caller has anyway: a request, a stream. */
@InternalIoApi
interface OwedWork {
    suspend fun work()

    fun onEnd(how: WorkEnd)
}

/** [startOwed] on a path that runs for each request: [owed] is both blocks, so this costs what a bare `launch` does. It always begins. */
@InternalIoApi
fun CoroutineScope.startOwed(owed: OwedWork): Job =
    launch(start = CoroutineStart.UNDISPATCHED) {
        if (handedToItsDispatcher()) owed.toItsEnd() else doneElsewhere { owed.toItsEnd() }
    }

private suspend inline fun OwedWork.toItsEnd() {
    try {
        work()
    } catch (thrown: Throwable) {
        throw endedBy(thrown)
    }
    onEnd(WorkEnd.Returned)
}

private fun OwedWork.endedBy(thrown: Throwable): Throwable {
    val how = endOf(thrown)
    try {
        onEnd(how)
    } catch (late: Throwable) {
        return how.raisedWith(late)
    }
    return thrown
}

@InternalIoApi
@PublishedApi
internal fun endOf(thrown: Throwable): WorkEnd = if (thrown is CancellationException) WorkEnd.Cancelled(thrown) else WorkEnd.Threw(thrown)

/** What the scope hears when [late] was thrown after this end: the work's own throw first. */
@InternalIoApi
@PublishedApi
internal fun WorkEnd.raisedWith(late: Throwable): Throwable {
    if (this !is WorkEnd.Threw) return late
    if (thrown !== late) thrown.addSuppressed(late)
    return thrown
}

@InternalIoApi
@PublishedApi
internal fun WorkEnd.raise() =
    when (this) {
        is WorkEnd.Threw -> throw thrown
        is WorkEnd.Cancelled -> throw by
        WorkEnd.NeverRan, WorkEnd.Returned -> Unit
    }
