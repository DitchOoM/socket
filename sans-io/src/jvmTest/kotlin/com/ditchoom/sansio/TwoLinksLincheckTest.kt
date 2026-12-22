@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * Two links of one session, each pumped by a thread of its own, model checked with real code: the session has left the first, whose
 * carrier still reads, keeps bytes under credits and writes, while the second opens and works. At the end of every scenario each fact
 * is about the link whose pump made it, each link's offers and turns are whole and in order by themselves, the second link is
 * numbered 2, and each link counts its credits from zero.
 */
open class TwoLinksModel {
    /** Each dial answers when the test says, and is the link of whoever took it. */
    private class Dials(
        private val replaying: Replaying,
    ) : Transport {
        val dialled = ArrayList<Pair<Driven, Continuation<Failure>>>()
        override val memory: BufferFactory = BufferFactory.managed()
        override val clock =
            object : Clock {
                private val t = AtomicInteger()

                override fun now(): Nanos = Nanos(t.incrementAndGet().toLong())

                override suspend fun sleepUntil(time: Nanos) = Unit
            }

        /** The link's own carrier keeps going when the session is not on it any more. */
        override suspend fun run(session: Driven): Failure =
            suspendCoroutine { dialled.add(session.under { _, _ -> KeepsEverything() } to it) }

        override fun replay(): Replaying = replaying
    }

    /** Keeps four bytes of every offer under a credit of its own and writes a byte in every turn, whatever became of the session. */
    private class KeepsEverything : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val credit = Credit()
            input.keep(4, credit).close()
            credit.released(4.bytes, LaneWake { })
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            out.buffer().writeByte(1)
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    /** What one pump lends its link. */
    private class Pump :
        Inlet,
        Outlet {
        private val offered: PlatformBuffer = BufferFactory.managed().allocate(4.bytes)
        private val room: PlatformBuffer = BufferFactory.managed().allocate(64.bytes)

        override val bytes: ReadBuffer get() = offered

        override fun keep(length: Int): ByteSegments = throw UnsupportedOperationException()

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments {
            offered.position(offered.position() + length)
            return byteSegmentsOf(0L)
        }

        override fun buffer(): WriteBuffer = room

        override fun cut(mark: Mark) = Unit

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put = Put.Full

        fun offer(link: Driven) {
            offered.position(0)
            offered.setLimit(4)
            link.onBytes(this, Mark.None, Nanos(1)).let { }
        }

        fun turn(link: Driven) {
            room.resetForWrite()
            link.onFlush(this, Nanos(1)).let { }
        }
    }

    private object NoMachine : Machine {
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

    protected val recorder = Recorder((4096 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
    private val dials = Dials(Replaying.of(recorder, ZeroTime, BufferFactory.managed()))
    private val session =
        Session(
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = NoMachine

                override fun verdict(end: Failure): Failure = end
            },
            Limits.Default.withMaxInFlightOps(4),
            Reconnect.with { _, _, now -> ReconnectDecision.retryAt(now) },
        )
    private val oldPump = Pump()
    private val newPump = Pump()
    private var newIsOpen = false

    init {
        suspend { session.runOn(dials) }.startCoroutine(Continuation(EmptyCoroutineContext) { })
        val (old, dial) = dials.dialled[0]
        old.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
        // The session leaves the link while it is up: its dial is over, and the next one waits.
        dial.resume(End.WeFinished)
    }

    @Operation(nonParallelGroup = "old")
    fun oldOffer() = oldPump.offer(dials.dialled[0].first)

    @Operation(nonParallelGroup = "old")
    fun oldTurn() = oldPump.turn(dials.dialled[0].first)

    @Operation(nonParallelGroup = "new")
    fun newOpens() {
        if (newIsOpen) return
        newIsOpen = true
        dials.dialled[1].first.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
    }

    @Operation(nonParallelGroup = "new")
    fun newOffer() {
        if (newIsOpen) newPump.offer(dials.dialled[1].first)
    }

    @Operation(nonParallelGroup = "new")
    fun newTurn() {
        if (newIsOpen) newPump.turn(dials.dialled[1].first)
    }

    @Validate
    fun eachLinksFactsAreItsOwnAndInOrder() {
        val facts =
            recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<LinkFact>()
        val opened = facts.filterIsInstance<LinkOpened>().map { it.link.raw }
        check(opened == (1..opened.size).toList()) { "links opened as $opened" }
        for ((link, its) in facts.groupBy { it.link.raw }) {
            check(its.first() is LinkOpened) { "link $link began with ${its.first()}" }
            var open: LinkFact? = null
            var credits = 0
            for (f in its.drop(1)) {
                when (f) {
                    is Arrived, is FlushBegan -> {
                        check(open == null) { "$f inside $open" }
                        open = f
                    }
                    is Released -> {
                        check(open is Arrived) { "$f outside an offer" }
                        check(f.credit == credits++) { "$f is not credit ${credits - 1} of its link" }
                    }
                    is RoomGiven -> check(open is FlushBegan) { "$f outside a turn: $open" }
                    is Wanted -> {
                        check(open is Arrived) { "$f answers $open" }
                        open = null
                    }
                    is FlushEnded -> {
                        check(open is FlushBegan) { "$f ends $open" }
                        open = null
                    }
                    else -> error("no $f was made")
                }
            }
            check(open == null) { "link $link ends inside $open" }
        }
        recorder.release()
    }
}

/** The control: a turn of the old link recorded as the new one's, as one lane for both links did. The checks above must see it. */
class TwoLinksControl : TwoLinksModel() {
    @Operation(nonParallelGroup = "old")
    fun aFactOfTheOldLinkSaidToBeTheNewOnes() {
        recorder.add(Nanos(0), FlushBegan(Where.Session("session#1"), LinkNumber(2), Nanos(0)))
    }
}

private object ZeroTime : Clock {
    override fun now(): Nanos = Nanos(0)

    override suspend fun sleepUntil(time: Nanos) = Unit
}

class TwoLinksLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(20)
            .invocationsPerIteration(500)

    @Test
    fun twoLinksOnTwoThreadsKeepTheirFactsApart() {
        options().check(TwoLinksModel::class.java)
    }

    @Test
    fun theModelSeesAFactOfTheWrongLink() {
        val failure = assertFails { options().check(TwoLinksControl::class.java) }
        check("link 2 " in failure.toString() || "inside" in failure.toString()) { "it failed, but not on the links: $failure" }
    }
}
