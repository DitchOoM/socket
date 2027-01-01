package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.LookClock
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.LoopThread
import com.ditchoom.io.loop.ReadyOps
import com.ditchoom.io.loop.SelectedKeys
import com.ditchoom.io.loop.SelectorPoller
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** What the loop wakes, run in the order it was woken, one step at a time, on the script's second thread: the application's only thread. */
class ScriptedCallers :
    CoroutineDispatcher(),
    OutsideWork {
    private val steps = ArrayDeque<Runnable>()

    override val hasSteps: Boolean get() = steps.isNotEmpty()

    override fun runOne() = steps.removeFirst().run()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        steps.addLast(block)
    }
}

/**
 * The production [ChannelLoop] with its production poller over [system], on [system]'s clock. The loop has its own thread, as it asks which thread
 * it is on; what the script and the woken [callers] do runs on a second one while the loop's stands in a wait, so there is one order and no race.
 */
class ScriptedChannelLoop(
    val system: ScriptedSystem,
    recorder: LoopRecorder = LoopRecorder(),
    looks: LookClock = LookClock.Process,
) {
    val callers = ScriptedCallers()
    private val ended = CountDownLatch(1)
    private val other = Executors.newSingleThreadExecutor { Thread(it, "script").apply { isDaemon = true } }
    val loop: ChannelLoop =
        ChannelLoop(
            name = "scripted-loop",
            poller = SelectorPoller(SelectedKeys.ByConsumer, ReadyOps.OfKey, ScriptedSelector(system)),
            clock = recorder.noting { system.now }.let { time -> { time.now().value } },
            lateBoundNanos = NEVER_LATE,
            recorder = recorder,
            looks = looks,
            threadOf = ::endingThread,
        )

    init {
        system.outside = callers
        system.elsewhere =
            Elsewhere { step ->
                try {
                    other.submit(step).get()
                } catch (thrown: ExecutionException) {
                    throw thrown.cause ?: thrown
                }
            }
    }

    /** A connected channel of this loop's system. */
    fun channel(): ScriptedSocketChannel = ScriptedSocketChannel(system.socket()).also { it.configureBlocking(false) }

    /** Runs the loop until the script is over. */
    fun run() {
        loop.start()
        check(ended.await(BOUND_SECONDS, TimeUnit.SECONDS)) { "the loop did not end: ${system.count()}" }
        other.shutdown()
    }

    private fun endingThread(
        name: String,
        body: Runnable,
    ) = LoopThread(name) {
        try {
            body.run()
        } finally {
            ended.countDown()
        }
    }

    private companion object {
        const val NEVER_LATE = Long.MAX_VALUE

        /** Only what turns a loop that hangs into a failed test. */
        const val BOUND_SECONDS = 30L
    }
}
