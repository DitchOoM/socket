@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.OneShot
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** The offline pass of a session on a coroutine dispatcher, and the pump that takes the lane from it. Time is the test scheduler's. */
class OfflinePumpTests {
    private class SchedulerClock(
        private val scheduler: TestCoroutineScheduler,
    ) : Clock {
        override fun now(): Nanos = Nanos(scheduler.currentTime * MILLI)

        override suspend fun sleepUntil(time: Nanos) = delay((time.raw - now().raw).nanoseconds)

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot = droppableShot(time, on, wake)
    }

    /** A machine that does nothing: a message counts as sent once it ran. */
    private object Still : Machine {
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

    private object Stills : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = Still

        override fun verdict(end: Failure): Failure = end
    }

    /** Expires at [expires] milliseconds; [inThePass] runs each time it is asked. */
    private class Message(
        private val session: Session,
        private val expires: Long,
        private val inThePass: () -> Unit = {},
    ) : Op() {
        private var seq = Seq(-1)
        val log = StringBuilder()

        override fun offline(now: Nanos): Due {
            log.append("asked@${now.raw / MILLI};")
            inThePass()
            if (now.raw < expires * MILLI) return Due.at(Nanos(expires * MILLI))
            val _ = session.settle(seq, OpResult(0))
            return Due.Never
        }

        override fun run(now: Nanos) {
            log.append("run;")
        }

        override fun settled(outcome: OpResult) {
            log.append("settled;")
        }

        override fun ended(end: Failure) {
            log.append("ended $end;")
        }

        override fun save(into: CallBuilder) = Unit

        fun send() {
            session.reserve(this, { error("full") }, { error("ended $it") }) { seq = it }
            val _ = session.submit(seq)
        }
    }

    /** A link nothing arrives on; it says when it was closed. */
    private class SilentLink : ByteLink {
        var closes = 0

        override val info: LinkInfo get() = LinkInfo.ByteStream

        override suspend fun read(
            into: WriteBuffer,
            to: LinkReads,
        ): Unit = awaitCancellation()

        override suspend fun write(
            segments: List<ReadBuffer>,
            to: LinkWrites,
        ) = to.written()

        override suspend fun finish(to: LinkWrites) = to.written()

        override fun stop(code: EndCode) = Unit

        override suspend fun abort(code: EndCode) = Unit

        override suspend fun close() {
            closes++
        }
    }

    /** Dials until [made], then runs the real pump. */
    private class Dialling(
        override val clock: Clock,
    ) : Transport {
        val made = CompletableDeferred<Unit>()
        val link = SilentLink()
        override val memory: BufferFactory = BufferFactory.managed()

        override suspend fun run(session: Driven): Failure {
            made.await()
            return drive(link, session, clock, Limits.Default, 1.KiB, memory)
        }
    }

    private fun TestScope.dialling() = Dialling(SchedulerClock(testScheduler))

    private fun session() = Session(Stills, Limits.Default, Reconnect.Never)

    @Test
    fun aDroppedTimerIsGoneAndAKeptOneWakesOnce() =
        runTest {
            val clock = SchedulerClock(testScheduler)
            var wakes = 0
            val dropped = clock.wakeAt(Nanos(5_000 * MILLI), coroutineContext) { wakes++ }
            runCurrent()
            dropped.cancel()
            advanceUntilIdle()
            assertEquals(0L, currentTime, "no timer is left to wait for")
            val _ = clock.wakeAt(Nanos(3_000 * MILLI), coroutineContext) { wakes++ }
            advanceUntilIdle()
            assertEquals(3_000L, currentTime)
            assertEquals(1, wakes)
        }

    @Test
    fun aMessageExpiresWhileTheDialHangsAndACancelledScopeEndsTheRest() =
        runTest {
            val session = session()
            val dialling = dialling()
            val running = async { session.runOn(dialling) }
            runCurrent()
            val short = Message(session, expires = 2_000)
            val long = Message(session, expires = 60_000)
            short.send()
            long.send()
            assertEquals("", short.log.toString(), "the caller's thread runs nothing")
            testScheduler.advanceTimeBy(2_001)
            assertEquals("asked@0;asked@2000;settled;", short.log.toString())
            running.cancelAndJoin()
            assertEquals("asked@0;ended ${End.WeFinished};", long.log.toString())
            val ended = currentTime
            advanceUntilIdle()
            assertEquals(ended, currentTime, "the timer of what was still queued is gone")
        }

    /** Its dial ends as the one who runs the session is cancelled: what it opened is answered, so the caller can close it. */
    private class DialsAsItsRunnerIsCancelled(
        override val clock: Clock,
    ) : Transport {
        val runner = CompletableDeferred<Job>()
        var answered = "nothing"
        override val memory: BufferFactory = BufferFactory.managed()

        override suspend fun run(session: Driven): Failure {
            answered =
                session.dialUnlessAbandoned("abandoned") {
                    runner.await().cancel()
                    "opened"
                }
            return End.WeFinished
        }
    }

    @Test
    fun aDialThatEndedAsItsRunnerWasCancelledIsAnsweredWithWhatItOpened() =
        runTest {
            val session = session()
            val dials = DialsAsItsRunnerIsCancelled(SchedulerClock(testScheduler))
            val running = launch { session.runOn(dials).let { } }
            dials.runner.complete(running)
            running.join()
            assertEquals("opened", dials.answered)
        }

    @Test
    fun whatIsQueuedRunsOnceTheRealPumpHasTheLane() =
        runTest {
            val session = session()
            val dialling = dialling()
            // The link is made in the middle of the pass.
            val message = Message(session, expires = 60_000) { dialling.made.complete(Unit) }
            val running = async { session.runOn(dialling) }
            runCurrent()
            message.send()
            runCurrent()
            assertEquals("asked@0;run;", message.log.toString())
            advanceUntilIdle()
            assertEquals(0L, currentTime, "the link dropped the offline timer")
            running.cancelAndJoin()
        }

    @Test
    fun aLinkMadeAfterAPassThrewIsClosedAndTheSessionEndsWithWhatWasThrown() =
        runTest {
            val session = session()
            val dialling = dialling()
            val bug = IllegalStateException("a bug in a protocol")
            val message = Message(session, expires = 60_000) { throw bug }
            val running = async { runCatching { session.runOn(dialling) } }
            runCurrent()
            message.send()
            runCurrent()
            dialling.made.complete(Unit)
            val thrown = running.await().exceptionOrNull()
            // A coroutine boundary may copy what it rethrows, with the original as its cause.
            assertTrue(thrown === bug || thrown?.cause === bug, "$thrown")
            assertEquals(1, dialling.link.closes)
            assertEquals("asked@0;ended ${End.Threw(bug)};", message.log.toString())
        }

    private companion object {
        const val MILLI = 1_000_000L
    }
}
