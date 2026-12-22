@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.tape

import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.core.edge.TurnOrder
import com.ditchoom.quic.quiche.core.testing.ClockTap
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference

/** What the test process does with the core's calls. */
internal sealed interface TapeMode {
    /** Nothing: the api and the io are used as they are. The default; a runner that keeps evidence sets [Record]. */
    data object Off : TapeMode

    /** Every call is told to a [Tape] of the test; a failed test writes them. */
    data object Record : TapeMode

    /**
     * The core is answered from the tapes of one recorded test, each api the test makes from the next of them, as they were made; and
     * the test's io, clock and turns are checked against the tape of their api.
     */
    class Replay(
        val players: List<TapePlayer>,
    ) : TapeMode {
        constructor(player: TapePlayer) : this(listOf(player))

        private val seated = AtomicReference(0)

        /** The player of the next api the test makes; the last one's again when it makes more than were recorded, which diverges. */
        fun next(): TapePlayer {
            while (true) {
                val was = seated.load()
                if (seated.compareAndSet(was, was + 1)) return players[minOf(was, players.lastIndex)]
            }
        }

        /** The player of the api the test made last. */
        fun latest(): TapePlayer = players[(seated.load() - 1).coerceIn(0, players.lastIndex)]
    }
}

/** The tape of one api the running test made, as its io, its clock and its turns are told to it. */
internal sealed interface TapeSeat {
    /** Nothing is kept or checked. */
    data object None : TapeSeat

    /** [sink] is told: a [Tape] records it, a player's checker compares it. */
    class Told(
        val sink: CallSink,
    ) : TapeSeat

    /** [io] as the api of this seat uses it: itself, or told to its tape. */
    fun io(io: DatagramBatchIo): DatagramBatchIo =
        when (this) {
            None -> io
            is Told -> TapedDatagramIo(io, sink)
        }

    /** What this seat's clock tells when it is read, or null when nothing is kept or checked. */
    fun clockTap(): ClockTap? =
        when (this) {
            None -> null
            is Told ->
                ClockTap { nanos ->
                    sink.open(TapeIoOp.CLOCK_NOW)
                    sink.answer(nanos)
                    sink.close(false)
                }
        }

    fun sink(): CallSink? =
        when (this) {
            None -> null
            is Told -> sink
        }
}

/**
 * The tapes of the test that is running, and the one place that decides whether a test's api is the platform's, a recording of it,
 * or the player. A runner sets [mode] before the tests (the JVM's does, from the task's properties) and calls [begin] and [take]
 * around each test; a test that wants its calls kept takes its api from [api] (`platformQuicheApi()` does), and right after it the
 * [seat] its io, clock and turns are told to.
 */
internal object TapeBook {
    @Volatile var mode: TapeMode = TapeMode.Off

    private val made = AtomicReference<List<Tape>>(emptyList())
    private val budget = AtomicReference(TapeBudget())

    /** A test begins: the tapes of the one before are given up, their memory with them, and it has a budget of its own. */
    fun begin() {
        take().forEach { it.release() }
        budget.store(TapeBudget())
    }

    /** The tapes the running test made, and none after: whoever takes them [releases][Tape.release] them. */
    fun take(): List<Tape> = made.exchange(emptyList())

    /** [real] as the running test uses it: itself, a recording of it that the test's tape holds, or the player's. */
    fun api(real: QuicheApi): QuicheApi =
        when (val m = mode) {
            TapeMode.Off -> real
            TapeMode.Record -> RecordingQuicheApi(real, Tape(budget.load())).also { recording -> add(recording.tape) }
            is TapeMode.Replay -> m.next().api
        }

    /** The seat of the api [api] gave last. */
    fun seat(): TapeSeat =
        when (val m = mode) {
            TapeMode.Off -> TapeSeat.None
            TapeMode.Record -> made.load().lastOrNull()?.let { TapeSeat.Told(it) } ?: TapeSeat.None
            is TapeMode.Replay -> TapeSeat.Told(m.latest().checker)
        }

    /** The order the simulation of the latest api goes by: the one its test [stated], or in a replay the choices its tape holds. */
    fun order(stated: TurnOrder): TurnOrder =
        when (val m = mode) {
            TapeMode.Off, TapeMode.Record -> stated
            is TapeMode.Replay ->
                when (stated) {
                    TurnOrder.Stated -> stated
                    is TurnOrder.Seeded, is TurnOrder.Picked -> TurnOrder.Picked(m.latest().data.turns())
                }
        }

    private fun add(tape: Tape) {
        while (true) {
            val was = made.load()
            if (made.compareAndSet(was, was + tape)) return
        }
    }
}
