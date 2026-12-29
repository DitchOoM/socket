package com.ditchoom.io.loop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** [PollingDriver]'s order of calls, pass by pass, on a scripted poller and a scripted [LoopPass]. */
class PollingDriverTests {
    private val log = ArrayList<String>()

    /** Answers each wait with the next scripted cause and logs it; [onWait] runs inside the wait. */
    private inner class ScriptedPoller(
        private val causes: List<WakeCause>,
    ) : Poller {
        private var next = 0
        var wakes = 0
        var onWait: () -> Unit = {}

        override fun add(
            socket: SocketRef,
            token: Int,
        ): PollerAnswer = PollerAnswer.Taken

        override fun remove(token: Int) = Unit

        override fun interest(
            token: Int,
            write: WriteInterest,
        ): PollerAnswer = PollerAnswer.Taken

        override fun await(
            until: NextDue,
            ready: ReadyTokens,
            now: Nanos,
        ): WakeCause {
            log += "await ${until.fold(none = { "none" }, due = { "$it" })}"
            onWait()
            return causes[next++]
        }

        override fun wake() {
            wakes++
        }

        override fun close() = Unit
    }

    private inner class ScriptedPass(
        private val passes: Int,
        private val due: NextDue = NextDue.None,
        private val work: () -> Unit = {},
    ) : LoopPass {
        private var ran = 0
        val slept = ArrayList<Slept>()
        var failure: Throwable = NoFailure

        override fun started(now: Nanos) {
            log += "started"
        }

        override fun pass(now: Nanos): NextDue {
            log += "pass"
            ran++
            work()
            return due
        }

        override fun passed(
            began: Nanos,
            ended: Nanos,
        ): AfterPass = if (ran == passes) AfterPass.End else AfterPass.Wait

        override fun sleeping() {
            log += "sleeping"
        }

        override fun slept(
            sleep: Slept,
            from: Nanos,
            woke: Nanos,
        ) {
            slept += sleep
            log += "slept"
        }

        override fun failed(failure: Throwable) {
            this.failure = failure
            log += "failed"
        }
    }

    private object NoFailure : Throwable()

    private var clock = 0L
    private val time = LoopTime { Nanos(clock++) }

    @Test
    fun aLoopWithNothingHandedOverBlocksInThePollerUntilItsNextDueBetweenPasses() {
        val poller = ScriptedPoller(listOf(WakeCause.Deadline))
        val port = testPort(poller)
        val loop = ScriptedPass(passes = 2, due = NextDue.at(40L))
        PollingDriver(poller, port, time, ReadyTokens(4)).drive(loop)
        assertEquals(listOf("started", "pass", "sleeping", "await 40", "slept", "pass"), log)
        assertEquals(listOf<Slept>(Slept.Waited.of(WakeCause.Deadline)), loop.slept)
    }

    @Test
    fun workHandedOverBeforeTheSleepSkipsItAndTheLoopLooksWithoutWaiting() {
        val poller = ScriptedPoller(listOf(WakeCause.Readable))
        val port = testPort(poller)
        port.submit(TestWork())
        val loop = ScriptedPass(passes = 2)
        PollingDriver(poller, port, time, ReadyTokens(4)).drive(loop)
        // The look's deadline is the time the pass ended: a wait that does not block.
        assertEquals(listOf("started", "pass", "await 1", "slept", "pass"), log)
        assertSame(Slept.Looked.of(WakeCause.Readable), loop.slept.single())
    }

    /** Work that is there again at every pass keeps no socket waiting: each wait it skips is a look at the sockets instead. */
    @Test
    fun aLoopThatAlwaysHasWorkLooksAtItsSocketsBeforeEveryPass() {
        val poller = ScriptedPoller(List(PASSES - 1) { WakeCause.Deadline })
        val port = testPort(poller)
        val loop = ScriptedPass(passes = PASSES) { port.poke() }
        PollingDriver(poller, port, time, ReadyTokens(4)).drive(loop)
        assertEquals(List(PASSES - 1) { Slept.Looked.of(WakeCause.Deadline) }, loop.slept.toList())
        assertEquals(List(PASSES) { "pass" }, log.filter { it == "pass" })
        for (i in log.indices) if (log[i] == "pass" && i > 1) assertEquals("slept", log[i - 1], "a pass with no look before it")
    }

    @Test
    fun workHandedOverDuringTheLookWakesNothing() {
        val poller = ScriptedPoller(listOf(WakeCause.Deadline))
        val port = testPort(poller)
        port.poke()
        poller.onWait = { port.submit(TestWork()) }
        PollingDriver(poller, port, time, ReadyTokens(4)).drive(ScriptedPass(passes = 2))
        assertEquals(0, poller.wakes, "the loop was awake again before it looked, so the hand-over had nothing to wake")
    }

    @Test
    fun workHandedOverDuringABlockingWaitWakesThePollerOnce() {
        val poller = ScriptedPoller(listOf(WakeCause.Woken))
        val port = testPort(poller)
        poller.onWait = {
            port.submit(TestWork())
            port.submit(TestWork())
        }
        PollingDriver(poller, port, time, ReadyTokens(4)).drive(ScriptedPass(passes = 2))
        assertEquals(1, poller.wakes, "one wake per sleep")
    }

    @Test
    fun aPassThatEndsTheLoopIsNotFollowedByASleep() {
        val poller = ScriptedPoller(emptyList())
        PollingDriver(poller, testPort(poller), time, ReadyTokens(4)).drive(ScriptedPass(passes = 1))
        assertEquals(listOf("started", "pass"), log)
    }

    @Test
    fun whatAPassThrowsEndsTheLoopThroughFailedOnce() {
        val poller = ScriptedPoller(emptyList())
        val thrown = IllegalStateException("pass")
        val loop =
            object : LoopPass {
                var failures = 0
                var seen: Throwable = NoFailure

                override fun pass(now: Nanos): NextDue = throw thrown

                override fun passed(
                    began: Nanos,
                    ended: Nanos,
                ) = AfterPass.Wait

                override fun failed(failure: Throwable) {
                    failures++
                    seen = failure
                }
            }
        PollingDriver(poller, testPort(poller), time, ReadyTokens(4)).drive(loop)
        assertEquals(1, loop.failures)
        assertSame(thrown, loop.seen)
    }

    @Test
    fun theDriverReadsTheTimeOnceBeforeThePassesAndOnceAfterEachPassAndEachWait() {
        val poller = ScriptedPoller(listOf(WakeCause.Deadline, WakeCause.Deadline))
        PollingDriver(poller, testPort(poller), time, ReadyTokens(4)).drive(ScriptedPass(passes = 3))
        // started, then per pass: after the pass; per wait: after the wait.
        assertEquals(1L + 3 + 2, clock)
    }

    private companion object {
        const val PASSES = 5
    }
}
