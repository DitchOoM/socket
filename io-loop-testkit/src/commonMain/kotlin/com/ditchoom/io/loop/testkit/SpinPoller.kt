package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import kotlin.concurrent.atomics.AtomicInt

/**
 * A [Poller] with no operating system under it: it watches [FakeSource]s, and its wait spins on their flags and its wake
 * word, a few hundred looks back to back and then a millisecond's pause between looks. Level-triggered, as a selector is. What a test or a candidate loop runs on
 * where no real poller exists; it passes [PollerContract] like the real ones.
 */
class SpinPoller : Poller {
    private val sources = HashMap<SocketRef, FakeSource>()
    private var slots = Array<Slot>(INITIAL_TOKENS) { Slot.Vacant }
    private val woken = AtomicInt(NOT_WOKEN)
    private val closed = AtomicInt(OPEN)

    private sealed interface Slot {
        data object Vacant : Slot

        class Watched(
            val source: FakeSource,
        ) : Slot {
            var write = WriteInterest.None
        }
    }

    /** A source this poller can watch, readable once filled, and writable unless stuffed. */
    fun source(): FakeSource = FakeSource(opaqueRef()).also { sources[it.ref] = it }

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer {
        // A handle this poller did not make is one it cannot watch, as a descriptor is to a selector.
        val source = sources[socket] ?: return PollerAnswer.Taken
        if (token >= slots.size) slots = Array(maxOf(token + 1, slots.size * 2)) { if (it < slots.size) slots[it] else Slot.Vacant }
        slots[token] = Slot.Watched(source)
        return PollerAnswer.Taken
    }

    override fun remove(token: Int) {
        if (token < slots.size) slots[token] = Slot.Vacant
    }

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer {
        if (token >= slots.size) return PollerAnswer.Taken
        when (val slot = slots[token]) {
            is Slot.Watched -> slot.write = write
            Slot.Vacant -> Unit
        }
        return PollerAnswer.Taken
    }

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        // The wait is timed on the caller's clock: [now] says where it stands against this one.
        val skew = KitClock.now() - now
        var looks = 0
        while (true) {
            when (look(ready)) {
                Seen.Nothing -> Unit
                Seen.Readable -> return WakeCause.Readable
                Seen.Writable -> return WakeCause.Writable
            }
            if (woken.exchange(NOT_WOKEN) == WOKEN) return WakeCause.Woken
            val due = until.fold(none = { false }, due = { KitClock.now().value - skew >= it })
            if (due) return WakeCause.Deadline
            if (++looks > SPINS) pauseMillis(1)
        }
    }

    /** What a wait that began now would end for, without waiting: what a loop driven in virtual time asks between its passes. */
    fun look(ready: ReadyTokens): Seen {
        ready.clear()
        var seen = Seen.Nothing
        for (token in slots.indices) {
            when (val slot = slots[token]) {
                is Slot.Watched -> {
                    val readable = slot.source.readable && slot.write != WriteInterest.Alone
                    val writable = slot.source.hasRoom && slot.write != WriteInterest.None
                    if (readable || writable) ready.add(token)
                    if (readable) {
                        seen = Seen.Readable
                    } else if (writable && seen == Seen.Nothing) {
                        seen = Seen.Writable
                    }
                }
                Slot.Vacant -> Unit
            }
        }
        return seen
    }

    /** What [look] saw. */
    enum class Seen { Nothing, Readable, Writable }

    override fun wake() {
        if (closed.load() == OPEN) woken.store(WOKEN)
    }

    override fun close() {
        closed.store(CLOSED)
    }

    private companion object {
        const val INITIAL_TOKENS = 16
        const val SPINS = 500
        const val NOT_WOKEN = 0
        const val WOKEN = 1
        const val OPEN = 0
        const val CLOSED = 1
    }
}

/** A [SpinPoller]'s source: readable from [fill] until [drain], from any thread. */
class FakeSource internal constructor(
    override val ref: SocketRef,
) : FullSource {
    private val filled = AtomicInt(EMPTY)
    private val room = AtomicInt(ROOM)

    val readable: Boolean get() = filled.load() == FILLED

    /** Whether a send would be taken: until [stuff], and again from [makeRoom]. */
    val hasRoom: Boolean get() = room.load() == ROOM

    override fun stuff() = room.store(FULL)

    override fun makeRoom() = room.store(ROOM)

    override fun fill() = filled.store(FILLED)

    override fun drain() = filled.store(EMPTY)

    override fun close() = drain()

    private companion object {
        const val EMPTY = 0
        const val FILLED = 1
        const val FULL = 0
        const val ROOM = 1
    }
}
