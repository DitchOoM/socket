@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.testkit.flight

import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeSource
import com.ditchoom.outcome.Value

/** Whether a body's evidence of its failure was taken: once, by whichever of a detection and the failure comes first. */
internal sealed interface Snapshot {
    data object NotTaken : Snapshot

    /** A detection is writing it now. */
    data object Taking : Snapshot

    /** A detection wrote [evidence]. */
    class Taken(
        val evidence: EvidenceWritten,
    ) : Snapshot
}

/** Whether a caller claimed a body's snapshot, or found it [seen] claimed. */
internal sealed interface Claim {
    data object Won : Claim

    class Lost(
        val seen: Snapshot,
    ) : Claim
}

/** One outermost recorded body, as its evidence is taken: its name's site, its root job, its resume trail and its start. */
internal class BodyCapture(
    val site: Throwable,
    val root: Job,
    val trail: ResumeTrail,
) {
    val begun = TimeSource.Monotonic.markNow()
    private val snapshot = AtomicReference<Snapshot>(Snapshot.NotTaken)

    /** Claims the snapshot: the first caller wins, every later one sees who did. */
    fun claim(): Claim = if (snapshot.compareAndSet(Snapshot.NotTaken, Snapshot.Taking)) Claim.Won else Claim.Lost(snapshot.load())

    /** The winner of [claim] wrote [evidence]. */
    fun took(evidence: EvidenceWritten) = snapshot.store(Snapshot.Taken(evidence))
}

/** The outermost recorded body running now, if any. */
internal sealed interface Recorded {
    data object Idle : Recorded

    class Running(
        val capture: BodyCapture,
    ) : Recorded
}

/** What [captureNow] came to. */
sealed interface Captured {
    /** This call took the running body's evidence: [evidence] names its files. */
    @Value
    class Taken internal constructor(
        val evidence: EvidenceWritten,
    ) : Captured

    /** An earlier detection or the body's failure took it: a body's evidence is taken once. */
    data object Earlier : Captured

    /** No recorded body is running. */
    data object NoBody : Captured
}

/**
 * Writes the running recorded body's evidence now, where the test finds its failure, before it throws: a child's
 * failure cancels every sibling before the body's wrapper sees it, so evidence taken there shows the aftermath. Writes
 * what the stall watch writes, named `<method>.detected.*` and headed with [reason]: the job tree, the resume trail
 * (frozen first, so the cancellation that follows is not kept), the coroutines, every thread's stack, on a device the
 * heap, the loops stopped and connections ended so far, and every live connection's recording when the watch is on.
 * Once per body: the first detection wins, a later one returns [Captured.Earlier], and the body's failure then names
 * these files and writes only the connections that ended. Lock-free; callable from any thread.
 */
fun captureNow(reason: String): Captured = TestFlights.captureNow(reason)
