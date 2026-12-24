@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

/**
 * A close on one thread and the first turns of a link on another, model checked with real code. A turn before the machine is reached aborts
 * the link when it finds the close, and goes on when it does not; the recording must say which it was, or a replay does the other. So, at
 * every interleaving: the first turn aborted exactly when the recording has it as the one that saw the close, and no later turn aborts.
 */
open class CloseSeenModel {
    private object ZeroClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private class Parked(
        private val replaying: Replaying,
    ) : Transport {
        override val clock: Clock get() = ZeroClock
        override val memory: BufferFactory = BufferFactory.managed()
        lateinit var driven: Driven

        override suspend fun run(session: Driven): Failure = suspendCoroutine { driven = session }

        override fun replay(): Replaying = replaying
    }

    private object Quiet : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.More

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class Out : Outlet {
        val buffer: PlatformBuffer = BufferFactory.managed().allocate(16.bytes)

        override fun buffer(): WriteBuffer = buffer

        override fun cut(mark: Mark) = Unit

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put = Put.Full
    }

    private val recorder = Recorder((256 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
    private val transport = Parked(Replaying.of(recorder, ZeroClock, BufferFactory.managed()))
    private val room = Out()
    private var aborted = false
    private val session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = Quiet

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default.withMaxInFlightOps(4),
            Reconnect.Never,
        )

    init {
        suspend { session.runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { })
        transport.driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
    }

    @Operation(nonParallelGroup = "app")
    fun close() = session.close(60.seconds, EndCode.None)

    /** A pump runs no turn after one that aborted. */
    @Operation(nonParallelGroup = "lane")
    fun turn() {
        if (aborted) return
        val next = transport.driven.onFlush(room, Nanos(0))
        aborted = next.fold({ false }, { false }, { false }, { true })
    }

    /** Whether [fact] is one the check goes by. */
    protected open fun reads(fact: ReplayFact): Boolean = true

    @Validate
    fun theRecordingSaysWhichTurnFoundTheClose() {
        var turns = 0
        var saw = false
        for (r in recorder.recording().all) {
            val f = r.fact as ReplayFact
            if (!reads(f)) continue
            if (f is CloseSeen) saw = true
            if (f !is FlushEnded) continue
            val aborts = f.next.fold({ false }, { false }, { false }, { true })
            check(aborts == (saw && turns == 0)) { "turn $turns: aborted $aborts, recorded as the one that saw the close: $saw" }
            turns++
            saw = false
        }
        recorder.release()
    }
}

/** The control: a recording whose turns never say that they saw a close. The check above must notice. */
class UnsaidCloseControl : CloseSeenModel() {
    override fun reads(fact: ReplayFact): Boolean = fact !is CloseSeen
}

class CloseSeenLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(10)
            .invocationsPerIteration(1000)

    @Test
    fun aTurnThatFindsACloseSaysSoWhereverTheCloserIs() {
        options().check(CloseSeenModel::class.java)
    }

    @Test
    fun theModelSeesACloseThatNoTurnSaysItSaw() {
        val failure = assertFails { options().check(UnsaidCloseControl::class.java) }
        check(
            "aborted true, recorded as the one that saw the close: false" in failure.toString(),
        ) { "it failed, but not on that: $failure" }
    }
}
