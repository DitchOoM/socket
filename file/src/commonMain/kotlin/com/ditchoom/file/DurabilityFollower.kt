@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.file

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The [durability] saves are made with now, and the [power] it was chosen for. */
@ExperimentalIoApi
@Value
class DurabilityState(
    val power: Power,
    val durability: Durability,
) {
    override fun toString(): String = "DurabilityState(power=$power, durability=$durability)"
}

/**
 * The durability a program saves with, which follows the machine's power as [policy] says.
 *
 * ```kotlin given="scope: CoroutineScope, fs: FileSystem, path: FilePath, record: ReadBuffer, log: (String) -> Unit"
 * val saves = DurabilityFollower { before, now -> log("saves: $before -> $now") }
 * scope.launch { saves.follow() }
 * fs.append(path) {
 *     saves.covering(this) { append(record, saves) }
 * }
 * ```
 *
 * [state] is what holds now. Until the first reading, and whenever nothing follows, that is the policy's word for [Power.Unknown], which for
 * [DurabilityPolicy.ByPower] is the safe one. When a reading asks for a stronger level than before, every file under [covering] is synced to it at
 * once, so what was saved without waiting is on the drive too, and [onChange] is told after that.
 *
 * @param every how long [follow] waits between two readings of [power].
 * @param clock what [every] is measured on.
 * @param onChange told each change of [state], one after another, on the coroutine that runs [follow].
 */
@ExperimentalIoApi
class DurabilityFollower(
    private val policy: DurabilityPolicy = DurabilityPolicy.ByPower,
    private val power: PowerSource = PowerSource.System,
    private val every: Duration = 1.minutes,
    private val clock: Clock = MonotonicClock,
    private val onChange: (before: DurabilityState, now: DurabilityState) -> Unit = { _, _ -> },
) {
    private val current = AtomicReference(stateFor(Power.Unknown))
    private val covered = AtomicReference<List<Covered>>(emptyList())

    /** The durability saves are made with now, and the power it was chosen for. */
    val state: DurabilityState get() = current.load()

    private fun stateFor(power: Power) = DurabilityState(power, policy.durability(power))

    /** Reads the power now and every [every], until it is cancelled. One coroutine runs it. */
    suspend fun follow(): Nothing {
        while (true) {
            // The source and the clock may both answer without a point where a cancellation is seen.
            currentCoroutineContext().ensureActive()
            look()
            clock.sleepUntil(clock.now().after(every))
        }
    }

    private suspend fun look() {
        val now = stateFor(power.read())
        // Set before the files are synced: a save that comes after a file's sync sees the new level itself (see [append]).
        val before = current.exchange(now)
        if (before == now) return
        // A sync that fails is kept by its file, whose next save answers it.
        if (now.durability > before.durability) for (file in covered.load()) file.sync(now.durability).fold({ }, { })
        onChange(before, now)
    }

    /** While [block] runs, [file] is synced at once when the durability rises. */
    suspend fun <R> covering(
        file: AppendScope,
        block: suspend () -> R,
    ): R = covering(Covered { file.sync(it) }, block)

    /** While [block] runs, [file] is synced at once when the durability rises. */
    suspend fun <R> covering(
        file: WriteScope,
        block: suspend () -> R,
    ): R = covering(Covered { file.sync(it) }, block)

    private suspend fun <R> covering(
        file: Covered,
        block: suspend () -> R,
    ): R {
        change { it + file }
        try {
            return block()
        } finally {
            change { it - file }
        }
    }

    private inline fun change(to: (List<Covered>) -> List<Covered>) {
        while (true) {
            val seen = covered.load()
            if (covered.compareAndSet(seen, to(seen))) return
        }
    }

    private fun interface Covered {
        suspend fun sync(durability: Durability): Outcome<Durability, Failure>
    }
}

/** Where an append landed, and the durability it was made with, which the volume kept. */
@ExperimentalIoApi
@Value
class Saved(
    val at: FilePosition,
    val durability: Durability,
) {
    override fun toString(): String = "Saved(at=$at, durability=$durability)"
}

/** Appends [from] as [AppendScope.append] does, as durable as [saves] asks for when it answers, and answers which level that was. */
@ExperimentalIoApi
suspend fun AppendScope.append(
    from: ReadBuffer,
    saves: DurabilityFollower,
): Outcome<Saved, Failure> {
    val stored = from.remaining()
    val asked = saves.state.durability
    val at = append(from, asked).fold({ it }, { return Outcome.failed(it) })
    return raised(at, stored.toLong(), asked, saves)
}

/** Appends each of [from] as one gather, as durable as [saves] asks for when it answers, and answers which level that was. */
@ExperimentalIoApi
suspend fun AppendScope.append(
    from: List<ReadBuffer>,
    saves: DurabilityFollower,
): Outcome<Saved, Failure> {
    val stored = from.sumOf { it.remaining().toLong() }
    val asked = saves.state.durability
    val at = append(from, asked).fold({ it }, { return Outcome.failed(it) })
    return raised(at, stored, asked, saves)
}

/** The answer of an append of [stored] bytes made at [asked]. When the level rose meanwhile, the sync of the file may have come before the bytes, so they get one. */
private suspend fun AppendScope.raised(
    at: FilePosition,
    stored: Long,
    asked: Durability,
    saves: DurabilityFollower,
): Outcome<Saved, Failure> {
    val now = saves.state.durability
    if (now <= asked) return Outcome.ok(Saved(at, asked))
    return sync(now).fold({ Outcome.ok(Saved(at, now)) }, { Outcome.failed(appendFailure(at, stored.bytes, it)) })
}
