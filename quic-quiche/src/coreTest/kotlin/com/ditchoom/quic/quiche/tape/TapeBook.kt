@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.tape

import com.ditchoom.quic.quiche.QuicheApi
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

    /** The core is answered from [player]'s tape, and the test's io and clock are checked against it. */
    class Replay(
        val player: TapePlayer,
    ) : TapeMode
}

/**
 * The tapes of the test that is running, and the one place that decides whether a test's api is the platform's, a recording of it,
 * or the player. A runner sets [mode] before the tests (the JVM's does, from the task's properties) and calls [begin] and [take]
 * around each test; a test that wants its calls kept takes its api from [api] (`platformQuicheApi()` does).
 */
internal object TapeBook {
    @Volatile var mode: TapeMode = TapeMode.Off

    private val made = AtomicReference<List<Tape>>(emptyList())

    /** A test begins: the tapes of the one before are given up. */
    fun begin() = made.store(emptyList())

    /** The tapes the running test made, and none after. */
    fun take(): List<Tape> = made.exchange(emptyList())

    /** [real] as the running test uses it: itself, a recording of it that the test's tape holds, or the player's. */
    fun api(real: QuicheApi): QuicheApi =
        when (val m = mode) {
            TapeMode.Off -> real
            TapeMode.Record -> RecordingQuicheApi(real).also { recording -> add(recording.tape) }
            is TapeMode.Replay -> m.player.api
        }

    /** [io] as the running test uses it: itself, or told to the latest tape, or checked against the player's. */
    fun io(io: DatagramBatchIo): DatagramBatchIo =
        when (val m = mode) {
            TapeMode.Off -> io
            TapeMode.Record -> latest()?.let { TapedDatagramIo(io, it) } ?: io
            is TapeMode.Replay -> TapedDatagramIo(io, m.player.checker)
        }

    /** What a clock of the test tells when it is read, or null when nothing is kept or checked. */
    fun clockTap(): ClockTap? =
        when (val m = mode) {
            TapeMode.Off -> null
            TapeMode.Record -> latest()?.let { sink -> tapOf(sink) }
            is TapeMode.Replay -> tapOf(m.player.checker)
        }

    private fun tapOf(sink: CallSink) =
        ClockTap { nanos ->
            sink.open(TapeIoOp.CLOCK_NOW)
            sink.answer(nanos)
            sink.close(false)
        }

    private fun latest(): Tape? = made.load().lastOrNull()

    private fun add(tape: Tape) {
        while (true) {
            val was = made.load()
            if (made.compareAndSet(was, was + tape)) return
        }
    }
}
