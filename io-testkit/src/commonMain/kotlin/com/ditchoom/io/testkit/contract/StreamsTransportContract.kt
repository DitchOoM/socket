@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Arrival
import com.ditchoom.io.BidiStream
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.io.StreamCode
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.testkit.edge.MemoryKind
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * One connection whose streams a [Transport] runs sessions over: [transport] is one end's, and [peer], the other end, accepts what it opens.
 * The peer allows ONE bidirectional stream at a time, so an open beside a stream that goes on waits until both directions of that one ended.
 */
class StreamsTransportRig<C : StreamCode, S>(
    val transport: Transport,
    val peer: BidiStreams<S>,
    /** This carrier's code for a number. */
    val code: (Long) -> C,
    /** The peer closes the connection. The transport's end hears of it when what carries it arrives. */
    val peerCloses: suspend () -> Unit,
) where S : BidiStream, S : ResettableSendStream<C>, S : StoppableReceiveStream<C>

/**
 * What every sans-io [Transport] over the streams of a connection does, whatever carries them (QUIC, WebTransport, memory):
 *
 * - a run opens a stream and answers how that stream ended: `PeerFinished` once both directions finished, in either order; `PeerReset` with
 *   the peer's code, for a reset and for a stop our writes met; `WeReset` with ours; the connection's end when it ended first, whatever the
 *   machine was doing;
 * - a machine's stop and abort reach the peer with the machine's code, and a stop leaves our direction open;
 * - a run after the last one gets the next stream; at the peer's limit it waits for one; after the connection's end it answers that end;
 * - a run that is cancelled ends its stream so that the peer never takes a part for the whole, and leaves the transport usable;
 * - once the connection is closed every buffer of the transport's memory is back.
 *
 * An engine subclasses it with [rigs]: its rigs, whose transport's connection is configured with the memory given.
 */
abstract class StreamsTransportContract<C : StreamCode, S>(
    private val rigs: (BufferFactory) -> ContractFactory<StreamsTransportRig<C, S>>,
) where S : BidiStream, S : ResettableSendStream<C>, S : StoppableReceiveStream<C> {
    // ---- both ends finish --------------------------------------------------------------------------------------

    @Test
    @JupiterTest
    fun thePeerFinishesFirstAndStillReadsWhatWeSay() =
        test { rig ->
            val peer =
                accepting(rig) {
                    it.write { writeText("ask") }.mustSucceed()
                    it.closeWrite().mustSucceed()
                    it.readToEnd()
                }
            val run = start(rig, Talker(say = "answer", then = Then.FinishesAfterThePeer))
            assertIs<End.PeerFinished>(run.end())
            assertEquals("ask", run.machine.heard.toString())
            val read = peer.results.receive()
            assertEquals("answer", read.text)
            assertIs<End.PeerFinished>(read.end)
        }

    @Test
    @JupiterTest
    fun weFinishFirstAndStillReadWhatThePeerSays() =
        test { rig ->
            val peer =
                accepting(rig) {
                    val read = it.readToEnd()
                    it.write { writeText("answer") }.mustSucceed()
                    it.closeWrite().mustSucceed()
                    read
                }
            val run = start(rig, Talker(say = "ask", then = Then.Finishes))
            assertIs<End.PeerFinished>(run.end())
            assertEquals("answer", run.machine.heard.toString())
            val read = peer.results.receive()
            assertEquals("ask", read.text)
            assertIs<End.PeerFinished>(read.end)
        }

    // ---- resets and stops, with their codes -------------------------------------------------------------------

    @Test
    @JupiterTest
    fun thePeersResetEndsTheRunWithItsCode() =
        test { rig ->
            val peer =
                accepting(rig) {
                    it.readSome()
                    it.reset(rig.code(PEERS))
                    it.readToEnd()
                }
            val run = start(rig, Talker(say = "hello"))
            assertEquals(rig.code(PEERS).end, assertIs<End.PeerReset>(run.end()).code)
            assertIs<End.PeerReset>(peer.results.receive().end, "our open direction is reset, not finished, when the run ends")
        }

    @Test
    @JupiterTest
    fun aStopOfThePeerEndsTheRunWithItsCodeOnceWeWrite() =
        test { rig ->
            accepting(rig) {
                it.readSome()
                it.stop(rig.code(PEERS))
                it.write { writeText(FLOOD) }.mustSucceed()
                it.readToTheEnd()
            }
            val run = start(rig, Talker(say = "hello"))
            assertEquals(rig.code(PEERS).end, assertIs<End.PeerReset>(run.end()).code)
        }

    @Test
    @JupiterTest
    fun anAbortEndsBothDirectionsAtThePeerWithTheMachinesCode() =
        test { rig ->
            val peer =
                accepting(rig) {
                    it.readSome()
                    it.write { writeText(ABORT) }.mustSucceed()
                    it.readToEnd().end to it.writeUntilItFails()
                }
            val run = start(rig, Talker(say = "hello"))
            assertEquals(OURS, assertIs<WireCode>(assertIs<End.WeReset>(run.end()).code).wire)
            val (read, written) = peer.results.receive()
            assertEquals(rig.code(OURS).end, assertIs<End.PeerReset>(read).code)
            assertEquals(rig.code(OURS).end, assertIs<End.PeerReset>(written).code)
        }

    @Test
    @JupiterTest
    fun anAbortWithoutACodeIsTheCarriersCodeForNone() =
        test { rig ->
            val peer =
                accepting(rig) {
                    it.readSome()
                    it.write { writeText(ABORT) }.mustSucceed()
                    it.readToEnd().end
                }
            val run = start(rig, Talker(say = "hello", abortWith = EndCode.None))
            assertIs<End.WeReset>(run.end())
            assertEquals(rig.code(0).end, assertIs<End.PeerReset>(peer.results.receive()).code)
        }

    @Test
    @JupiterTest
    fun aStopOfOursReachesThePeersWritesAndLeavesOurDirectionOpen() =
        test { rig ->
            val peer =
                accepting(rig) {
                    it.readSome()
                    it.write { writeText(STOP) }.mustSucceed()
                    val written = it.writeUntilItFails()
                    written to it.readToEnd()
                }
            val run = start(rig, Talker(say = "hello"))
            assertIs<End.PeerFinished>(run.end())
            val (written, read) = peer.results.receive()
            assertEquals(rig.code(OURS).end, assertIs<End.PeerReset>(written).code)
            assertIs<End.PeerFinished>(read.end, "a stop ends the peer's direction only")
            assertTrue(read.text.endsWith(AFTER_STOP), "what we said after the stop arrived: ${read.text}")
        }

    // ---- one stream after another -----------------------------------------------------------------------------

    @Test
    @JupiterTest
    fun aSecondRunAfterTheFirstEndedGetsAStreamOfItsOwn() =
        test { rig ->
            val peer = accepting(rig) { it.echo() }
            for (text in listOf("first", "second", "third")) {
                assertEquals(text, exchanged(rig, text))
                assertEquals(text, peer.results.receive())
            }
        }

    @Test
    @JupiterTest
    fun atThePeersLimitARunWaitsForTheStreamBeforeIt() =
        test { rig ->
            val release = CompletableDeferred<Unit>()
            val peer = holdingTheFirst(rig, release)
            val first = start(rig, Talker(say = "first", then = Then.FinishesAfterThePeer))
            assertEquals("first", peer.first.await())
            val second = start(rig, Talker(say = "second", then = Then.Finishes))
            letRun()
            assertFalse(second.machine.up.isCompleted, "a second stream opened beside the only one the peer allows")
            release.complete(Unit)
            assertIs<End.PeerFinished>(first.end())
            assertIs<End.PeerFinished>(second.end())
            assertEquals("second", second.machine.heard.toString())
        }

    // ---- a run that is given up -------------------------------------------------------------------------------

    @Test
    @JupiterTest
    fun aRunCancelledWhileItOpensLeavesTheNextOneItsStream() = givenUpWhileOpening { it.job.cancelAndJoin() }

    @Test
    @JupiterTest
    fun aSessionClosedWhileItOpensEndsAtOnce() =
        givenUpWhileOpening {
            it.session.close(within = 1.minutes, code = EndCode.None)
            assertIs<End.WeFinished>(it.end())
        }

    private fun givenUpWhileOpening(giveUp: suspend (Run) -> Unit) =
        test { rig ->
            val release = CompletableDeferred<Unit>()
            val peer = holdingTheFirst(rig, release)
            val first = start(rig, Talker(say = "first", then = Then.FinishesAfterThePeer))
            assertEquals("first", peer.first.await())
            val waiting = start(rig, Talker(say = "never", then = Then.Finishes))
            letRun()
            giveUp(waiting)
            assertFalse(waiting.machine.up.isCompleted, "the machine of a run that was given up ran")
            release.complete(Unit)
            assertIs<End.PeerFinished>(first.end())
            assertEquals("third", exchanged(rig, "third"))
        }

    @Test
    @JupiterTest
    fun aRunCancelledWhileItWritesResetsItsStream() =
        test { rig ->
            val begun = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val peer =
                accepting(rig) {
                    if (begun.isCompleted) {
                        it.echo().let { null }
                    } else {
                        it.readSome()
                        begun.complete(Unit)
                        // Nothing is read meanwhile: where the carrier holds writes back, one waits as the cancel comes.
                        cancelled.await()
                        it.readToTheEnd()
                    }
                }
            val run = start(rig, Talker(say = "", then = Then.Floods))
            begun.await()
            letRun()
            run.job.cancelAndJoin()
            cancelled.complete(Unit)
            assertIs<End.PeerReset>(peer.results.receive(), "the peer took a cut stream for a whole one")
            assertEquals("next", exchanged(rig, "next"))
        }

    @Test
    @JupiterTest
    fun aRunCancelledWhileItReadsResetsItsStream() =
        test { rig ->
            var first = true
            val begun = CompletableDeferred<Unit>()
            val peer =
                accepting(rig) {
                    if (first) {
                        first = false
                        it.readSome()
                        begun.complete(Unit)
                        it.readToEnd().end
                    } else {
                        it.echo().let { null }
                    }
                }
            val run = start(rig, Talker(say = "hello"))
            begun.await()
            letRun()
            run.job.cancelAndJoin()
            assertIs<End.PeerReset>(peer.results.receive(), "the peer took a cut stream for a whole one")
            assertEquals("next", exchanged(rig, "next"))
        }

    @Test
    @JupiterTest
    fun aRunCancelledAsItFinishesGivesThePeerTheWholeOrAReset() =
        test { rig ->
            val peer =
                accepting(rig) {
                    val read = it.readToEnd()
                    if (read.text == "next") {
                        it.write { writeText("next") }.mustSucceed()
                        it.closeWrite().mustSucceed()
                    }
                    read
                }
            // The machine cuts its finish in the flush that says it all; the write and the finish behind it are under way.
            val run = start(rig, Talker(say = WHOLE, then = Then.Finishes))
            run.machine.finished.await()
            run.job.cancelAndJoin()
            assertEquals("next", exchanged(rig, "next"))
            // A stream that was reset before a byte of it left is one the peer may never have seen: then the next one is the first it has.
            var read = peer.results.receive()
            while (read.text != "next") {
                if (read.end ===
                    End.PeerFinished
                ) {
                    assertEquals(WHOLE.length, read.text.length, "a part was finished as if it were the whole")
                }
                read = peer.results.receive()
            }
        }

    // ---- the connection ends ----------------------------------------------------------------------------------

    @Test
    @JupiterTest
    fun theConnectionsEndIsTheAnswerOfARunThatReads() = endedByThePeer(Talker(say = "hello")) { it.readSome() }

    @Test
    @JupiterTest
    fun theConnectionsEndIsTheAnswerOfARunThatWrites() = endedByThePeer(Talker(say = "", then = Then.Floods)) { it.readSome() }

    @Test
    @JupiterTest
    fun theConnectionsEndIsTheAnswerOfARunThatFinishedAndReads() =
        endedByThePeer(Talker(say = "hello", then = Then.Finishes)) { assertIs<End.PeerFinished>(it.readToEnd().end) }

    @Test
    @JupiterTest
    fun theConnectionsEndIsTheAnswerOfARunThatOpens() =
        test { rig ->
            val began = CompletableDeferred<Unit>()
            val never = CompletableDeferred<Unit>()
            accepting(rig) {
                it.readSome()
                began.complete(Unit)
                never.await()
            }
            val first = start(rig, Talker(say = "first"))
            began.await()
            val waiting = start(rig, Talker(say = "never"))
            letRun()
            assertFalse(waiting.machine.up.isCompleted, "a second stream opened beside the only one the peer allows")
            // A carrier may end the streams before the connection, which makes room: the one that waited may open then, and hears the end on it.
            rig.peerCloses()
            assertIs<End.PeerClosed>(first.end())
            assertIs<End.PeerClosed>(waiting.end())
            never.complete(Unit)
        }

    /** The peer closes the connection once [reached] returned for [machine]'s stream: that run answers it, and so does the next. */
    private fun endedByThePeer(
        machine: Talker,
        reached: suspend (S) -> Unit,
    ) = test { rig ->
        val at = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        accepting(rig) {
            reached(it)
            at.complete(Unit)
            never.await()
        }
        val run = start(rig, machine)
        at.await()
        letRun()
        rig.peerCloses()
        assertIs<End.PeerClosed>(run.end())
        assertIs<End.PeerClosed>(start(rig, Talker(say = "late")).end(), "a run after the connection's end")
        never.complete(Unit)
    }

    // ---- the pieces -------------------------------------------------------------------------------------------

    /** [body] on a fresh rig over a pool that is whole again once the rig is closed. */
    private fun test(body: suspend CoroutineScope.(StreamsTransportRig<C, S>) -> Unit) =
        MemoryKind.PooledNative.memory().let { memory ->
            val made = rigs(memory.factory)
            val closed =
                object : ContractFactory<StreamsTransportRig<C, S>> {
                    override suspend fun create(): StreamsTransportRig<C, S> = made.create()

                    override suspend fun dispose() {
                        made.dispose()
                        memory.assertHome()
                    }
                }
            runContractTest(closed) {
                val work = Job(coroutineContext[Job])
                try {
                    CoroutineScope(coroutineContext + work).body(closed.create())
                } finally {
                    work.cancelAndJoin()
                }
            }
        }

    /** Every stream of the transport handled by [handle], what it answers in the order they ended. */
    private fun <R> CoroutineScope.accepting(
        rig: StreamsTransportRig<C, S>,
        handle: suspend (S) -> R,
    ): Accepting<R> =
        acceptingEach<S, R>({ rig.peer.acceptEach(it) }) { arrival ->
            when (arrival) {
                is Arrival.Confirmed -> handle(arrival.stream)
                is Arrival.Early -> handle(arrival.confirmed().getOrElse { throw AssertionError("the handshake ended with $it") })
            }
        }

    /** What the first stream said once it is held open. */
    private class Holding(
        val first: Deferred<String>,
    )

    /** The first stream is held open until [release]; every other is echoed. */
    private fun CoroutineScope.holdingTheFirst(
        rig: StreamsTransportRig<C, S>,
        release: Deferred<Unit>,
    ): Holding {
        val first = CompletableDeferred<String>()
        accepting(rig) {
            if (first.isCompleted) {
                it.echo()
            } else {
                first.complete(it.readSome())
                release.await()
                it.closeWrite().mustSucceed()
                it.readToEnd().text
            }
        }
        return Holding(first)
    }

    private class Run(
        val machine: Talker,
        val session: Session,
        val job: Deferred<Failure>,
    ) {
        suspend fun end(): Failure = job.await()
    }

    private fun CoroutineScope.start(
        rig: StreamsTransportRig<C, S>,
        machine: Talker,
    ): Run {
        val session = Session(OneMachine(machine), Limits.Default, Reconnect.Never)
        return Run(machine, session, async(start = CoroutineStart.UNDISPATCHED) { session.runOn(rig.transport).last })
    }

    /** One run that says [text] and answers what it heard until both ends finished. */
    private suspend fun CoroutineScope.exchanged(
        rig: StreamsTransportRig<C, S>,
        text: String,
    ): String {
        val run = start(rig, Talker(say = text, then = Then.Finishes))
        assertIs<End.PeerFinished>(run.end())
        return run.machine.heard.toString()
    }

    /** Answers what it read, whole; a stream that was reset (a carrier may open one for a run that was given up) gets no answer. */
    private suspend fun S.echo(): String {
        val read = readToEnd()
        if (read.end === End.PeerFinished) {
            write { writeText(read.text) }.mustSucceed()
            closeWrite().mustSucceed()
        }
        return read.text
    }

    /** The first bytes that arrive. */
    private suspend fun S.readSome(): String {
        var text = ""
        read { text = readString() }.mustSucceed()
        return text
    }

    /** Drops what comes until the stream ends. */
    private suspend fun S.readToTheEnd(): End = readEach { skip() }

    /** Writes until a write fails, and answers why. */
    private suspend fun S.writeUntilItFails(): Failure {
        while (true) {
            write { writeText(LINE) }.fold({ }, { return it })
            // A carrier that takes everything at once must let the machine run.
            yield()
        }
    }

    /** Lets what was started run into its wait. No assertion rests on it having got there: it makes the later step more often than not. */
    private suspend fun letRun() = repeat(TURNS) { yield() }

    private class OneMachine(
        private val machine: Machine,
    ) : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = machine

        override fun verdict(end: Failure): Failure = end
    }

    /** What a [Talker] does once it has said its text: nothing, its finish at once or after the peer's, or writing without end. */
    private enum class Then { Waits, Finishes, FinishesAfterThePeer, Floods }

    /** Says [say], hears what comes, and does what the peer's text asks: [ABORT], [STOP] or [FLOOD]. */
    private class Talker(
        private var say: String,
        private var then: Then = Then.Waits,
        private val abortWith: EndCode = RawCode(OURS),
    ) : Machine {
        val heard = StringBuilder()

        /** The machine was asked for its first output: its stream is up. */
        val up = CompletableDeferred<Unit>()

        /** Our direction was cut. */
        val finished = CompletableDeferred<Unit>()
        private var peerFinished = false
        private var aborts = false
        private var stopped = false

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val bytes = input.bytes
            heard.append(bytes.readText(bytes.remaining()))
            if (mark == Mark.Finished) peerFinished = true
            if (ABORT in heard) aborts = true
            if (FLOOD in heard) then = Then.Floods
            if (STOP in heard && !stopped) {
                stopped = true
                say += AFTER_STOP
                then = Then.Finishes
                return Want.stop(RawCode(OURS))
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            up.complete(Unit)
            if (aborts) return Next.abort(abortWith)
            if (finished.isCompleted) return Next.Idle
            var room = out.buffer()
            while (say.isNotEmpty() && room.remaining() > 0) {
                val part = say.take(room.remaining())
                room.writeText(part)
                say = say.drop(part.length)
                room = out.buffer()
            }
            val done =
                when (then) {
                    Then.Waits -> false
                    Then.Finishes -> true
                    Then.FinishesAfterThePeer -> peerFinished
                    Then.Floods -> {
                        room.writeText("x".repeat(room.remaining()))
                        false
                    }
                }
            if (done && say.isEmpty()) {
                finished.complete(Unit)
                out.cut(Mark.Finished)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private companion object {
        const val PEERS = 0x33L
        const val OURS = 7L
        const val ABORT = "!abort"
        const val STOP = "!stop"
        const val FLOOD = "!flood"
        const val AFTER_STOP = "after the stop"
        const val TURNS = 8
        val LINE = "line ".repeat(200)
        val WHOLE = "whole".repeat(8_000)
    }
}
