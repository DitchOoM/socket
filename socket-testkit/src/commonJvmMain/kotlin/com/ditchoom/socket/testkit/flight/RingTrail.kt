package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.CopyableThreadContextElement
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.coroutines.CoroutineContext

/** How many coroutines a dump names, the unfinished first; the rest are counted on a last line. */
private const val MAX_FOLLOWED = 2000

/** How often a dump rereads a coroutine's last event that its thread is writing before it gives up on it. */
private const val READ_TRIES = 1000

/** What a coroutine's thread did: began running it, or left it while its job was active (suspended) or not (ended). */
internal enum class Step(
    val word: String,
) {
    Resumed("RESUMED"),
    Suspended("SUSPENDED"),
    Ended("ENDED"),
}

/** The trail for this run: a ring of [events] when [setting] is `on`, else nothing, for why. */
internal fun trailOf(
    setting: String,
    events: Int,
): ResumeTrail = if (setting == "on") RingTrail(events) else NoTrail("core.coroutines.dump is not on for this run")

/** Where a ring reads when an event happened, in nanos: the monotonic clock, or a test's. */
internal fun interface EventClock {
    fun nanos(): Long
}

/** Whether a ring still records. */
private enum class Recording { On, Frozen }

/**
 * The latest [capacity] resumes and suspensions of the coroutines under one recorded body, in a fixed ring. Recording
 * takes no lock and allocates nothing: an event claims a slot from an atomic cursor and writes preallocated atomic
 * arrays. A slot's stamp is its event's sequence number plus one once written and zero while it is being written, so a
 * dump skips a slot caught mid-write. Each coroutine also keeps its own last event, which no number of later events
 * overwrites. Once frozen it records nothing more, so a dump taken after shows the trail as it stood at the freeze.
 */
internal class RingTrail(
    private val capacity: Int,
    private val clock: EventClock = EventClock(System::nanoTime),
) : ResumeTrail {
    private val begun = clock.nanos()
    private val cursor = AtomicLong()
    private val stamps = AtomicLongArray(capacity)
    private val coroutines = AtomicIntegerArray(capacity)
    private val steps = AtomicIntegerArray(capacity)
    private val threads = AtomicReferenceArray<String>(capacity)
    private val threadIds = AtomicLongArray(capacity)
    private val times = AtomicLongArray(capacity)
    private val ids = AtomicInteger()
    private val followed = ConcurrentLinkedQueue<TrailElement>()
    private val recording = AtomicReference(Recording.On)

    override val element: CoroutineContext = TrailElement(this, nextId())

    internal fun nextId(): Int = ids.getAndIncrement()

    internal fun follow(coroutine: TrailElement) {
        followed.add(coroutine)
    }

    internal fun frozen(): Boolean = recording.get() == Recording.Frozen

    /** Records [step] of [coroutine] on the current thread, now; returns when it happened, in nanos since the body began. */
    internal fun record(
        coroutine: Int,
        step: Step,
        thread: Thread,
    ): Long {
        val at = clock.nanos() - begun
        val seq = cursor.getAndIncrement()
        val slot = (seq % capacity).toInt()
        stamps.set(slot, 0)
        coroutines.set(slot, coroutine)
        steps.set(slot, step.ordinal)
        threads.set(slot, thread.name)
        threadIds.set(slot, threadIdOf(thread))
        times.set(slot, at)
        stamps.set(slot, seq + 1)
        return at
    }

    override fun freeze() = recording.set(Recording.Frozen)

    /** How many events the ring has counted, kept or since overwritten. */
    internal fun recorded(): Long = cursor.get()

    /** The ring as it stood when the dump began; each coroutine's last event as read after it, so never older than the ring's. */
    override fun dump(): ResumesDump {
        val end = cursor.get()
        val start = maxOf(0L, end - capacity)
        val kept = HashMap<Int, MutableList<String>>()
        for (seq in start until end) {
            val slot = (seq % capacity).toInt()
            if (stamps.get(slot) != seq + 1) continue
            val coroutine = coroutines.get(slot)
            val line = eventLine(times.get(slot), Step.entries[steps.get(slot)], threads.get(slot), threadIds.get(slot))
            if (stamps.get(slot) == seq + 1) kept.getOrPut(coroutine) { ArrayList() } += line
        }
        // A body that started thousands of coroutines names its unfinished ones, wherever they started, then the ended ones
        // newest first: the coroutine that ended just before a stall is the one a reader of the dump needs, not the first.
        val all =
            followed
                .map { it to it.last() }
                .sortedWith(compareBy({ (coroutine, last) -> coroutine.ended(last) }, { (coroutine, last) -> last.order(coroutine) }))
        if (all.size <= 1) return ResumesDump.Empty
        val now = clock.nanos() - begun
        val text = StringBuilder()
        val dropped = if (start == 0L) "none dropped" else "the oldest $start dropped"
        val state = if (frozen()) "frozen" else "recording"
        text.append("resume trail: a ring of $capacity events, $end recorded, $dropped, $state; ")
        text.append("times since the body began, dumped at ${seconds(now)}; unfinished coroutines first\n")
        for ((coroutine, last) in all.take(MAX_FOLLOWED)) {
            val lines = kept[coroutine.id].orEmpty()
            text.append(coroutine.header(lines.size, last)).append('\n')
            for (line in lines) text.append("  ").append(line).append('\n')
            text.append("  ").append(coroutine.lastLine(last, now)).append('\n')
        }
        if (all.size > MAX_FOLLOWED) text.append("+").append(all.size - MAX_FOLLOWED).append(" more coroutines\n")
        return ResumesDump.Taken(text.toString())
    }
}

/** Who a followed coroutine is, read from its context the first time it ran. */
private sealed interface Followed {
    data object NotYet : Followed

    class As(
        val name: String,
        val job: Job,
    ) : Followed

    class Jobless(
        val name: String,
    ) : Followed
}

/** A coroutine's last event, as a dump read it. */
internal sealed interface LastRead {
    class Settled(
        val step: Step,
        val thread: String,
        val threadId: Long,
        val at: Long,
        val events: Long,
    ) : LastRead

    /** Its thread kept writing it for every reread. */
    data object Unsettled : LastRead
}

/**
 * Where a coroutine sorts among its kind: an unfinished one by [id], an ended one by when its thread left it, newest first.
 * Its job completes, and a join on it returns, before that thread leaves it. One ended by its complete job alone, with a
 * last step other than its end, sorts by that step's stamp.
 */
private fun LastRead.order(coroutine: TrailElement): Long =
    when (this) {
        is LastRead.Settled -> if (coroutine.ended(this)) -at else coroutine.id.toLong()
        is LastRead.Unsettled -> coroutine.id.toLong()
    }

/**
 * One coroutine's place in a [RingTrail]: a copy per coroutine launched under the body, so [id] names one coroutine. A
 * coroutine runs on one thread at a time, so its last event has one writer; [version] is odd while that writer is mid-way
 * and lets a dump read the event whole.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class TrailElement(
    private val trail: RingTrail,
    val id: Int,
) : CopyableThreadContextElement<Unit> {
    companion object Key : CoroutineContext.Key<TrailElement>

    override val key: CoroutineContext.Key<TrailElement> get() = Key

    private val who = AtomicReference<Followed>(Followed.NotYet)
    private val version = AtomicLong()

    @Volatile private var lastStep = 0

    @Volatile private var lastThread = ""

    @Volatile private var lastThreadId = 0L

    @Volatile private var lastAt = 0L

    @Volatile private var events = 0L

    override fun updateThreadContext(context: CoroutineContext) {
        remember(Step.Resumed)
        if (who.get() === Followed.NotYet) {
            val name = context[CoroutineName]?.name ?: "unnamed"
            val job = context[Job]
            if (who.compareAndSet(Followed.NotYet, if (job == null) Followed.Jobless(name) else Followed.As(name, job))) trail.follow(this)
        }
    }

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: Unit,
    ) {
        val active =
            when (val followed = who.get()) {
                is Followed.As -> followed.job.isActive
                is Followed.Jobless, is Followed.NotYet -> true
            }
        remember(if (active) Step.Suspended else Step.Ended)
    }

    private fun remember(step: Step) {
        if (trail.frozen()) return
        val thread = Thread.currentThread()
        version.incrementAndGet()
        lastAt = trail.record(id, step, thread)
        lastStep = step.ordinal
        lastThread = thread.name
        lastThreadId = threadIdOf(thread)
        events++
        version.incrementAndGet()
    }

    override fun copyForChild(): CopyableThreadContextElement<Unit> = TrailElement(trail, trail.nextId())

    override fun mergeForChild(overwritingElement: CoroutineContext.Element): CoroutineContext =
        when (overwritingElement) {
            is TrailElement -> overwritingElement.copyForChild()
            else -> overwritingElement
        }

    /**
     * Whether the coroutine ended: its last event was its end, or its job is complete, as an undispatched coroutine that
     * never suspended has, its thread leaving it before its job completes. An unread one counts as unfinished.
     */
    fun ended(last: LastRead): Boolean =
        when (last) {
            is LastRead.Settled ->
                last.step == Step.Ended ||
                    when (val followed = who.get()) {
                        is Followed.As -> stateOf(followed.job).let { it == JobState.Completed || it == JobState.Cancelled }
                        is Followed.Jobless, is Followed.NotYet -> false
                    }
            is LastRead.Unsettled -> false
        }

    fun last(): LastRead {
        repeat(READ_TRIES) {
            val before = version.get()
            if (before % 2 == 0L) {
                val read = LastRead.Settled(Step.entries[lastStep], lastThread, lastThreadId, lastAt, events)
                if (version.get() == before) return read
            }
        }
        return LastRead.Unsettled
    }

    /** `#<id> <name> <JobClass> <state>: <n> events, <k> in the ring`, its name and job as the job tree writes them. */
    fun header(
        inRing: Int,
        last: LastRead,
    ): String {
        val total =
            when (last) {
                is LastRead.Settled -> last.events
                is LastRead.Unsettled -> inRing.toLong()
            }
        val held = if (inRing.toLong() == total) "all in the ring" else "$inRing in the ring when the dump began"
        return when (val followed = who.get()) {
            is Followed.As -> "#$id ${followed.name} ${followed.job::class.simpleName ?: "anonymous"} ${stateOf(
                followed.job,
            )}: $total events, $held"
            is Followed.Jobless -> "#$id ${followed.name} jobless: $total events, $held"
            is Followed.NotYet -> "#$id never ran"
        }
    }

    /** `last: <STEP> on <thread> at +<t> s, <what followed>`, judged against its job's state at [now]. */
    fun lastLine(
        last: LastRead,
        now: Long,
    ): String =
        when (last) {
            is LastRead.Unsettled -> "last: unread, its thread was writing it"
            is LastRead.Settled -> {
                val state =
                    when (val followed = who.get()) {
                        is Followed.As -> stateOf(followed.job)
                        is Followed.Jobless, is Followed.NotYet -> JobState.Active
                    }
                val since = seconds(now - last.at).removePrefix("+")
                val verdict =
                    when (last.step) {
                        Step.Resumed -> if (state == JobState.Active) "still running" else "its job $state"
                        Step.Suspended ->
                            if (state == JobState.Active || state == JobState.Cancelling) {
                                "never resumed ($since before the dump)"
                            } else {
                                "its job $state"
                            }
                        Step.Ended -> "its job $state"
                    }
                "last: ${last.step.word} on ${threadOf(last.thread, last.threadId)} at ${seconds(last.at)}, $verdict"
            }
        }
}

/** `+<t> s <STEP> on <thread>`. */
private fun eventLine(
    at: Long,
    step: Step,
    thread: String,
    threadId: Long,
): String = "${seconds(at)} ${step.word} on ${threadOf(thread, threadId)}"

/** A thread's name without the ` @coroutine#n` suffix coroutine debug mode adds while it runs one, and its id. */
private fun threadOf(
    name: String,
    id: Long,
): String = "${name.substringBefore(" @")} (tid $id)"

private fun seconds(nanos: Long): String = String.format(Locale.ROOT, "+%.6f s", nanos / 1e9)

/** `Thread.threadId()` is JDK 19+, absent from the Android API levels the test apps run on. */
@Suppress("DEPRECATION")
private fun threadIdOf(thread: Thread): Long = thread.id
