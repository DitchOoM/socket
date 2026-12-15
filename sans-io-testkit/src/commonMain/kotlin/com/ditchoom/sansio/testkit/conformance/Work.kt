package com.ditchoom.sansio.testkit.conformance

/**
 * What one run of a case at one split cost the machine, counted in units that do not depend on the runner's speed: the same
 * case and split give the same count on the JVM, Kotlin/Native and JS, on a laptop and on a slow simulator.
 *
 * The kit counts what it can see: [steps] it played and [bytesFed] in them. A [com.ditchoom.sansio.testkit.MachineHarness]
 * adds what the machine was asked to do: [offers] (calls to `onBytes`), [offeredBytes] (the bytes those calls showed it,
 * so a machine that leaves bytes unread and is shown them again with every arrival grows quadratically here), and
 * [flushes] (calls to `onFlush`). A table with a machine of its own (no harness) calls [charge] for the work it can name.
 */
public class Work internal constructor() {
    /** Steps the run played (a split cuts one peer step into more). */
    public var steps: Long = 0
        internal set

    /** Bytes of peer steps the run played. */
    public var bytesFed: Long = 0
        internal set

    /** Calls to the machine's `onBytes`. */
    public var offers: Long = 0
        internal set

    /** Bytes shown to the machine across those calls, unread ones shown again counted again. */
    public var offeredBytes: Long = 0
        internal set

    /** Bytes the machine looked at, for a harness metering [Metering.Examined]: bytes it was shown again and did not look at are not counted. */
    public var examinedBytes: Long = 0
        internal set

    /** Calls to the machine's `onFlush`. */
    public var flushes: Long = 0
        internal set

    /** The most buffer capacity, in bytes, the run held at once: buffers a [HeldBuffers] made and nobody had freed. */
    public var heldPeak: Long = 0
        internal set

    /** The buffer capacity, in bytes, still held when the run ended: zero for a machine that gave back everything. */
    public var heldAtEnd: Long = 0
        internal set

    /** Units a table charged for work only it can see. */
    public var charged: Long = 0
        internal set

    /** The run's cost: every counter, one unit each. */
    public val total: Long get() = steps + bytesFed + offers + offeredBytes + examinedBytes + flushes + charged

    override fun toString(): String =
        "$total units (steps $steps, bytes fed $bytesFed, offers $offers, offered bytes $offeredBytes, examined bytes $examinedBytes, flushes $flushes, charged $charged); held peak $heldPeak bytes, held at end $heldAtEnd bytes"
}

/**
 * The [Work] of the run in progress, or none. A table's `observe` builds its machines wherever it likes, so the harnesses
 * report here instead of being handed a meter; a run is confined to the test's thread, as a harness is.
 */
public object WorkMeter {
    // Between runs the meter writes into a scratch nobody reads, so a harness used outside a table needs no check for "no run".
    private val idle = Work()

    internal var current: Work = idle
        private set

    internal fun start(work: Work) {
        current = work
    }

    internal fun stop() {
        current = idle
    }

    /** Charges [units] to the run in progress: for a table whose machine is not behind a harness. Outside a run it is lost. */
    public fun charge(units: Long) {
        current.charged += units
    }

    /** The bytes shown to machines in the run in progress so far: for a test of the meter itself. */
    internal fun offeredBytesSoFar(): Long = current.offeredBytes

    internal fun offered(bytes: Int) {
        current.offers++
        current.offeredBytes += bytes
    }

    /** An offer metered by what the machine looked at: the call counts, the bytes shown do not, [examined] does. */
    internal fun offeredExamined(examined: Long) {
        current.offers++
        current.examinedBytes += examined
    }

    internal fun heldChanged(delta: Long) {
        val work = current
        work.heldAtEnd += delta
        if (work.heldAtEnd > work.heldPeak) work.heldPeak = work.heldAtEnd
    }

    internal fun flushed() {
        current.flushes++
    }
}

/**
 * What a [com.ditchoom.sansio.testkit.MachineHarness] charges for the bytes it offers.
 *
 * [Shown] charges every byte of every offer, so a machine that leaves a partial line unread and is shown it again with each
 * arrival is charged the line again whether it scans it again or not: the cost of a machine that cannot remember where it
 * stopped, and a floor for one that can. [Examined] charges the bytes the machine looked at (an [ExaminedBuffer] counts
 * them), so a machine that resumes its scan costs each byte once and one that starts over costs the line again.
 */
public enum class Metering { Shown, Examined }

/**
 * What a run of a case with [bytes] peer bytes may cost: `base + perByte * bytes + squaredPermille * bytes^2 / 1000` units.
 *
 * A machine that reads what it can use and leaves the rest costs [perByte] a byte plus the [base] of opening it. One that
 * must see a whole line before it can act (it leaves the partial line unread and is shown it again with each arrival, the
 * harness's rule 1) costs the line's length squared when the peer sends it a byte at a time, if the harness meters what it
 * shows ([Metering.Shown]): that is the machine's design, not a blowup, and its table says so with a [squaredPermille]
 * measured from its own rows. A table whose machine remembers how far it scanned meters what the machine looked at
 * ([Metering.Examined]) and needs none: its budget is `base + perByte * bytes`, and a re-scan from the line's start fails it.
 * The table still fails when a run costs more than its row sizes explain, a per-split cost blowup (a re-parse of everything
 * buffered, work per byte growing with the input) being exactly that.
 */
public class WorkBudget(
    public val base: Long,
    public val perByte: Long,
    public val squaredPermille: Long = 0,
) {
    init {
        require(base >= 0 && perByte >= 0 && squaredPermille >= 0) { "a work budget is not negative" }
    }

    /** The most units a run of [bytes] peer bytes may take. */
    public fun allowed(bytes: Int): Long = base + perByte * bytes + squaredPermille * bytes * bytes / 1000

    override fun toString(): String = "$base + $perByte/byte" + (if (squaredPermille > 0) " + $squaredPermille/1000/byte^2" else "")
}

/**
 * What a run of a case with [bytes] peer bytes may hold: `base + perByte * bytes` bytes of buffer capacity at its peak. The bytes
 * of a case are the most a peer can have sent and a machine still be waiting for, so [perByte] says how many times over a
 * machine may hold what is waiting (a copy is 1, a buffer per piece is not a number), and [base] the buffers it keeps whatever
 * is waiting (one pooled buffer, however short the input). Capacity counts, not length: a 64 KiB buffer holding one byte is 64 KiB.
 */
public class HeldBudget(
    public val base: Long,
    public val perByte: Long,
) {
    init {
        require(base >= 0 && perByte >= 0) { "a held budget is not negative" }
    }

    /** The most bytes of capacity a run of [bytes] peer bytes may hold at once. */
    public fun allowed(bytes: Int): Long = base + perByte * bytes

    override fun toString(): String = "$base + $perByte/byte"
}
