@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertFails

/** A fact of [size] bytes that counts how often they were given back. */
class SizedFact(
    val id: Int,
    private val size: Int,
) : Fact(),
    ToyTraced,
    HoldsBytes {
    private val gave = AtomicInteger()
    override val at: Where get() = Where.Delivery
    override val level: Level get() = Level.Debug
    override val held: ByteCount get() = size.bytes
    val givenBack: Int get() = gave.get()

    override fun release() {
        gave.incrementAndGet()
    }

    override fun write(out: FactWriter): Unit = out.put("id", id)
}

/**
 * A [Recorder] that counts the bytes its facts hold, model checked: any thread records facts of several sizes and any
 * thread releases the recorder. At the end of every scenario (and after one more release): each fact told was given back
 * exactly once, none that is still kept was given back before, the budget counts exactly what is kept, and nothing is
 * left counted after the release.
 */
@Param(name = "size", gen = IntGen::class, conf = "1:3")
abstract class BytesModel {
    protected val facts = java.util.concurrent.CopyOnWriteArrayList<SizedFact>()
    protected val ids = AtomicInteger()
    protected abstract val recorder: Recorder<out Replayable>

    @Operation
    fun record(
        @Param(name = "size") size: Int,
    ) {
        val fact = SizedFact(ids.getAndIncrement(), size * Recorder.ENTRY_BYTES / 2)
        facts.add(fact)
        recorder.add(Nanos(fact.id.toLong()), fact)
    }

    protected fun checkKept() {
        val kept = recorder.recording().all.map { (it.fact as SizedFact) }
        val keptIds = kept.map { it.id }.toSet()
        check(kept.all { it.givenBack == 0 }) { "a kept fact was given back: ${kept.map { it.givenBack }}" }
        val cost = kept.sumOf { Recorder.ENTRY_BYTES + it.held.inWholeBytes }
        check(recorder.used.inWholeBytes == cost) { "the budget counts ${recorder.used}, the kept facts cost $cost" }
        check(facts.filter { it.id !in keptIds }.all { it.givenBack == 1 }) {
            "a fact not kept was not given back once: ${facts.filter { it.id !in keptIds }.map { it.id to it.givenBack }}"
        }
    }

    protected fun checkReleased() {
        recorder.release()
        check(facts.all { it.givenBack == 1 }) { "given back: ${facts.map { it.id to it.givenBack }}" }
        check(recorder.used.inWholeBytes == 0L) { "still counted after release: ${recorder.used}" }
    }
}

class StopBytesModel : BytesModel() {
    override val recorder = Recorder((6 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)

    @Validate
    fun accountingHoldsAndEverythingIsGivenBackOnce() {
        checkKept()
        check(recorder.used.inWholeBytes <= 6L * Recorder.ENTRY_BYTES) { "over the budget: ${recorder.used}" }
        checkReleased()
    }
}

class ReleaseRacesBytesModel : BytesModel() {
    override val recorder = Recorder((6 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)

    @Operation
    fun release() = recorder.release()

    @Validate
    fun everythingIsGivenBackOnceWhateverTheRaceWas() {
        checkReleased()
    }
}

/**
 * The order of a session's inputs, model checked with real code: callers on any thread place, submit and abandon, and the
 * lane (one thread: its operations never run at once) offers bytes and runs turns. At the end of every scenario the
 * recording has: every fact once, numbered without a gap; each place reserved before it is submitted or abandoned (one
 * caller's program order); each offer's [Arrived] before its [Wanted] and each turn's [FlushBegan] before its [FlushEnded],
 * with no other lane fact between (the lane's order); and a submitted call the lane runs only after it was recorded.
 */
open class SessionOrderModel {
    private class Parked(
        override val clock: Clock,
        private val replaying: Replaying,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()
        lateinit var driven: Driven

        override suspend fun run(session: Driven): Failure = suspendCoroutine { driven = session }

        override fun replay(): Replaying = replaying
    }

    private class Lent(
        private val session: Session,
    ) : Machine {
        val owed = ArrayList<Seq>()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            input.bytes.position(input.bytes.limit())
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            for (s in owed) session.settle(s, OpResult(0)).let { }
            owed.clear()
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class Place(
        private val machine: () -> Lent,
        private val describes: Boolean,
    ) : Op(),
        Describes {
        var seq = Seq(-1)

        override fun run(now: Nanos) {
            if (seq.raw >= 0) machine().owed.add(seq)
        }

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun describe(into: CallBuilder) {
            into.kind("place").number(seq.raw)
        }
    }

    private val clock =
        object : Clock {
            private val t = AtomicInteger()

            override fun now(): Nanos = Nanos(t.incrementAndGet().toLong())

            override suspend fun sleepUntil(time: Nanos) = Unit
        }
    protected val recorder = Recorder((4096 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
    private val transport = Parked(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
    private lateinit var lent: Lent
    private val session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = Lent(session).also { lent = it }

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default.withMaxInFlightOps(4),
            Reconnect.Never,
        )
    private val offered = Offer()
    private val room = Out()
    private val placed = AtomicInteger()

    init {
        suspend { session.runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { })
        transport.driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
    }

    private class Offer : Inlet {
        val buffer: PlatformBuffer = BufferFactory.managed().allocate(8.bytes)

        override val bytes: ReadBuffer get() = buffer

        override fun keep(length: Int): ByteSegments = throw UnsupportedOperationException()

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments = throw UnsupportedOperationException()
    }

    private class Out : Outlet {
        val buffer: PlatformBuffer = BufferFactory.managed().allocate(64.bytes)

        override fun buffer(): WriteBuffer = buffer

        override fun cut(mark: Mark) = Unit

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put = Put.Full
    }

    /** A caller places a call and submits it. */
    @Operation
    fun place() {
        val op = Place({ lent }, true)
        session.reserve(op, { }, { }) { seq ->
            op.seq = seq
            placed.incrementAndGet()
            session.submit(seq).let { }
        }
    }

    /** A caller places a call and gives up on it before submitting. */
    @Operation
    fun placeAndAbandon() {
        val op = Place({ lent }, true)
        session.reserve(op, { }, { }) { seq -> session.abandon(seq).let { } }
    }

    /** The lane offers four new bytes. */
    @Operation(nonParallelGroup = "lane")
    fun offer() {
        offered.buffer.position(0)
        transport.driven.onBytes(offered, Mark.None, Nanos(1)).let { }
        offered.buffer.position(offered.buffer.limit())
    }

    /** The lane runs a turn: ops are run, the machine settles them. */
    @Operation(nonParallelGroup = "lane")
    fun turn() {
        room.buffer.resetForWrite()
        transport.driven.onFlush(room, Nanos(1)).let { }
    }

    @Validate
    fun theRecordingIsInTheOrderItHappened() {
        val all = recorder.recording().all
        check(all.map { it.seq } == List(all.size) { it.toLong() }) { "a gap or a repeat: ${all.map { it.seq }}" }
        val facts = all.map { it.fact }
        // one caller's program order: a place is reserved before it is submitted or abandoned
        val reservedAt = HashMap<Long, Int>()
        facts.forEachIndexed { i, f ->
            when (f) {
                is Reserved -> reservedAt[f.seq] = i
                is Submitted -> check(reservedAt[f.seq]?.let { it < i } == true) { "submitted before reserved: ${f.seq}" }
                is Abandoned -> check(reservedAt[f.seq]?.let { it < i } == true) { "abandoned before reserved: ${f.seq}" }
                else -> Unit
            }
        }
        // the lane's order: a turn's two ends and an offer's two ends are not split by another lane fact
        var open: ReplayFact? = null
        for (f in facts) {
            when (f) {
                is Arrived -> {
                    check(open == null) { "an offer began inside $open" }
                    open = f
                }
                is Wanted -> {
                    check(open is Arrived) { "an answer to an offer that did not begin: $open" }
                    open = null
                }
                is FlushBegan -> {
                    check(open == null) { "a turn began inside $open" }
                    open = f
                }
                is FlushEnded -> {
                    check(open is FlushBegan) { "a turn ended that did not begin: $open" }
                    open = null
                }
                is RoomGiven -> check(open is FlushBegan) { "room given outside a turn: $open" }
                else -> Unit
            }
        }
        check(open == null) { "the recording ends inside $open" }
        // a call the lane ran was submitted before: every settled place was recorded as submitted
        val submitted = facts.filterIsInstance<Submitted>().map { it.seq }.toSet()
        if (::lent.isInitialized) {
            for (seq in lent.owed) {
                check(
                    seq.raw in submitted,
                ) { "the lane holds ${seq.raw}, never recorded as submitted" }
            }
        }
        recorder.release()
    }
}

/**
 * The control: the same model with one caller that records a call as submitted that was never reserved, as a lane that
 * lost the order would. The checks above must catch it; a model that passes this is not looking.
 */
class SessionOrderControl : SessionOrderModel() {
    @Operation
    fun submitWhatWasNeverReserved() {
        recorder.add(Nanos(0), Submitted(Where.Session("session#1"), 999L, CallParts.None))
    }
}

private fun sessionOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(2)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(0)
        .iterations(4)
        .invocationsPerIteration(40)

private fun bytesOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(0)
        .iterations(50)
        .invocationsPerIteration(1000)

class ReplayRecorderLincheckTest {
    @Test
    fun aRecorderThatCountsBytesKeepsExactAccountsWhoeverRecords() {
        bytesOptions().check(StopBytesModel::class.java)
    }

    @Test
    fun aReleaseRacingTheRecordingStillGivesEveryFactBackOnce() {
        bytesOptions().check(ReleaseRacesBytesModel::class.java)
    }

    @Test
    fun aSessionsInputsAreRecordedInTheOrderTheyHappenedWhoeverFeedsIt() {
        sessionOptions().check(SessionOrderModel::class.java)
    }

    @Test
    fun theSessionOrderModelFailsOnARecordingOutOfOrder() {
        val failure = assertFails { sessionOptions().check(SessionOrderControl::class.java) }
        check("submitted before reserved" in failure.toString()) { "it failed, but not on the order: $failure" }
    }
}
