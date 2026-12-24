package com.ditchoom.sansio

/** What a [Recorder] kept: from its start ([FromStart]), all of it ([HandedOver]), or only the latest ([Latest]). */
@ExperimentalSansIoApi
public sealed interface Kept

/** A recording with its start, so a replay can follow it: the compiler asks for it (`withReplay`). */
@ExperimentalSansIoApi
public sealed interface Replayable : Kept

/** The start, complete, up to a cut. */
@ExperimentalSansIoApi
public sealed interface FromStart : Replayable

/** Everything, given to a sink in parts. */
@ExperimentalSansIoApi
public sealed interface HandedOver : Replayable

/** The last facts, for reading only. */
@ExperimentalSansIoApi
public sealed interface Latest : Kept

/**
 * What a [Recorder] does when its budget is spent. No choice may make a network loop wait, and there is no default: no
 * choice is right for everyone.
 */
@ExperimentalSansIoApi
public sealed interface WhenFull<K : Kept> {
    /** Keep the start; stop for good at the first fact that does not fit ([Handed.CutAt]). */
    public object Stop : WhenFull<FromStart> {
        override fun toString(): String = "WhenFull.Stop"
    }

    /** Keep the last facts; the oldest make room. */
    public object DropOldest : WhenFull<Latest> {
        override fun toString(): String = "WhenFull.DropOldest"
    }

    /**
     * Give full parts to [to] on a worker and reuse their memory. If [to] is too slow and the budget is spent, or it
     * throws, the recording ends there and says so ([Handed.CutAt]); the connection never notices.
     */
    public class HandOver(
        public val to: RecordingSink,
    ) : WhenFull<HandedOver> {
        override fun toString(): String = "WhenFull.HandOver"
    }
}

/** Where a [WhenFull.HandOver] recorder gives its parts, on a worker, in order. What it throws ends the recording. */
@ExperimentalSansIoApi
public fun interface RecordingSink {
    public fun take(part: List<Recorded<Observed>>)

    public companion object {
        /** Takes nothing: what a recorder with no sink (`WhenFull.Stop`) has. */
        public val None: RecordingSink = RecordingSink { }
    }
}

/** Starts the job that hands a [Recorder]'s parts to its sink: never on the thread that recorded. */
@ExperimentalSansIoApi
public fun interface RecorderWorker {
    public fun run(job: () -> Unit)

    public companion object {
        /** Runs nothing: what a recorder has until a config's `observe` sets its worker. */
        public val None: RecorderWorker = RecorderWorker { }
    }
}

/** Why a recording of [Replayable] kind ended before its last fact. */
@ExperimentalSansIoApi
public sealed interface CutWhy {
    /** The budget was spent with [WhenFull.Stop]. */
    public object BudgetSpent : CutWhy {
        override fun toString(): String = "BudgetSpent"
    }

    /** The budget was spent while [WhenFull.HandOver]'s sink had not taken its parts. */
    public object SinkTooSlow : CutWhy {
        override fun toString(): String = "SinkTooSlow"
    }

    /** The recorder was released ([Recorder.release]): what it kept is given back, so it is empty. */
    public object Released : CutWhy {
        override fun toString(): String = "Released"
    }

    /** A recording cut on purpose to its first facts, to make it smaller ([RecordingEdit.KeepFirst]). */
    public object CutDown : CutWhy {
        override fun toString(): String = "CutDown"
    }

    /** A recording read back from a file that said it was cut, for [text]. */
    public class ReadBack internal constructor(
        public val text: String,
    ) : CutWhy {
        override fun toString(): String = text
    }

    /** The sink threw [cause]. */
    public class SinkFailed(
        public val cause: Throwable,
    ) : CutWhy {
        /** The type only: a thrown value's message can name anything. */
        override fun toString(): String = "SinkFailed(${cause::class.simpleName})"
    }
}

/** How a [Replayable] recording ended; a [Latest] one promises only its last facts and is always [Whole]. */
@ExperimentalSansIoApi
public sealed interface Handed {
    /** Every fact told is in it. */
    public object Whole : Handed {
        override fun toString(): String = "Handed.Whole"
    }

    /** Complete up to [time] on the recorder's clock; what came after is lost, for [why]: [lost] so far. */
    public class CutAt(
        public val time: Nanos,
        public val why: CutWhy,
        public val lost: Lost = Lost.Nothing,
    ) : Handed {
        override fun toString(): String = "Handed.CutAt(${time.raw} ns, $why${if (lost == Lost.Nothing) "" else ", lost $lost"})"
    }
}
