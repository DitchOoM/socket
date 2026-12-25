package com.ditchoom.io.loop

import com.ditchoom.testshared.HandedToObjectiveC
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a pass hands to Objective-C is let go of with the pass: the loop's thread ends with the process, and its own pool with it. */
class PassLetsGoTests {
    /** Whether each wait, and each look that waits for nothing, found gone what the pass before it had handed over. */
    private fun goneAtTheNextWait(skip: Boolean): List<Boolean> {
        val gone = ArrayList<Boolean>()
        val handed = HandedToObjectiveC()
        val poller =
            object : Poller by FakePoller() {
                override fun await(
                    until: NextDue,
                    ready: ReadyTokens,
                    now: Nanos,
                ): WakeCause {
                    gone += handed.isGone()
                    return WakeCause.Deadline
                }
            }
        val port = testPort(poller)
        val loop =
            object : LoopPass {
                private var ran = 0

                override fun pass(now: Nanos): NextDue {
                    handed.handOver()
                    if (skip) port.poke()
                    ran++
                    return NextDue.None
                }

                override fun passed(
                    began: Nanos,
                    ended: Nanos,
                ) = if (ran == PASSES) AfterPass.End else AfterPass.Wait

                override fun skipped() = SkippedSleep.Look

                override fun failed(failure: Throwable) = throw failure
            }
        var clock = 0L
        PollingDriver(poller, port, { Nanos(clock++) }, ReadyTokens(4)).drive(loop)
        return gone
    }

    @Test
    fun whatAPassHandedToObjectiveCIsGoneWhileTheLoopSleeps() = assertEquals(List(PASSES - 1) { true }, goneAtTheNextWait(skip = false))

    @Test
    fun aLoopThatNeverSleepsLetsGoAllTheSame() = assertEquals(List(PASSES - 1) { true }, goneAtTheNextWait(skip = true))

    private companion object {
        const val PASSES = 4
    }
}
