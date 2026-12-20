package com.ditchoom.testkit.app

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** What went wrong in an app replay, as [AppReplayFailed] lists it. */
@ExperimentalSansIoApi
sealed interface AppProblem {
    /** The words of the report for this problem. */
    fun describe(): String

    /**
     * The app asked for [asked], and the recording holds no call that fits. [closest] is the recorded call nearest to it, and
     * [differences] say how they differ, one line each; [notYetAsked] are the recorded calls the app has not made so far.
     */
    @Value
    class UnknownCall(
        val asked: String,
        val number: Int,
        val at: Duration,
        val closest: String,
        val differences: List<String>,
        val notYetAsked: List<String>,
    ) : AppProblem {
        override fun describe(): String =
            buildString {
                append("the app asked for something the recording does not hold\n")
                append("  asked:    $asked        (call $number of this test, at $at)\n")
                if (closest.isNotEmpty()) {
                    append("  closest:  $closest\n")
                    for (d in differences) append("              $d\n")
                }
                if (notYetAsked.isNotEmpty()) append("  not yet asked: ${notYetAsked.joinToString(" · ")}\n")
                append("If the app is right, record again.")
            }
    }

    /** [calls] are in the recording and the app never made them: said only when the test insists ([AppReplay.assertAllCallsMade]). */
    @Value
    class CallsNotMade(
        val calls: List<String>,
    ) : AppProblem {
        override fun describe(): String = "the recording holds calls the app never made: ${calls.joinToString(" · ")}"
    }

    /** The app's own code threw [what] while the replay ran: the test fails with it, after any call the recording did not hold. */
    @Value
    class AppThrew(
        val what: String,
    ) : AppProblem {
        override fun describe(): String = "the app threw $what"
    }

    /** The recording has a connection to [origin] that speaks [protocol], and the test gave no peer that plays it. */
    @Value
    class NoPeer(
        val protocol: String,
        val origin: String,
    ) : AppProblem {
        override fun describe(): String = "the recording also holds $protocol to $origin: add its peer"
    }
}

/** An app replay that went wrong: [problems] say what, and the test fails with all of them. */
@ExperimentalSansIoApi
class AppReplayFailed(
    val problems: List<AppProblem>,
) : AssertionError("AppReplayFailed: " + problems.joinToString("\n") { it.describe() }) {
    override fun toString(): String = "AppReplayFailed(${problems.size} problems)\n$message"
}

/**
 * The recorded calls of a replay and what became of them: [made] by the app, [unmade] still waiting, and [unknown] asked and not
 * in the recording. Read from [AppReplay.calls].
 */
@ExperimentalSansIoApi
@Value
class AppCalls(
    val made: List<String>,
    val unmade: List<String>,
    val unknown: List<String>,
)

/** One recorded call in the ledger: its peer says when the app made it. */
@ExperimentalSansIoApi
class CallSlot internal constructor(
    internal val line: String,
    private val ledger: CallLedger,
) {
    /** The app made this call: it is no longer waiting. Once. */
    fun made() = ledger.made(this)
}

/**
 * Where the peers of a replay tell their calls: every recorded call is [expect]ed when the peer starts, and each one is [CallSlot.made]
 * when the app makes it. A call the recording does not hold is [unknown], which fails the test even when the app catches the
 * error it got.
 */
@ExperimentalSansIoApi
@OptIn(ExperimentalAtomicApi::class)
class CallLedger internal constructor(
    private val onUnknown: (AppProblem.UnknownCall) -> Unit,
) {
    private class State(
        val waiting: List<CallSlot>,
        val made: List<String>,
        val unknown: List<AppProblem.UnknownCall>,
    )

    private val state = AtomicReference(State(emptyList(), emptyList(), emptyList()))

    /** A recorded call the app may make: [line] names it in the report. */
    fun expect(line: String): CallSlot {
        val slot = CallSlot(line, this)
        update { State(it.waiting + slot, it.made, it.unknown) }
        return slot
    }

    /** The recorded calls the app has not made yet. */
    fun notYetAsked(): List<String> = state.load().waiting.map { it.line }

    /** The call number of the next call the app makes, from one: it counts the calls made and the unknown ones. */
    fun nextNumber(): Int = state.load().let { it.made.size + it.unknown.size + 1 }

    /** The app asked for a call the recording does not hold: the test fails, as [problem] says. */
    fun unknown(problem: AppProblem.UnknownCall) {
        update { State(it.waiting, it.made, it.unknown + problem) }
        onUnknown(problem)
    }

    internal fun made(slot: CallSlot) = update { State(it.waiting - slot, it.made + slot.line, it.unknown) }

    internal fun problems(): List<AppProblem.UnknownCall> = state.load().unknown

    internal fun calls(): AppCalls = state.load().let { AppCalls(it.made, it.waiting.map { w -> w.line }, it.unknown.map { u -> u.asked }) }

    private inline fun update(change: (State) -> State) {
        while (true) {
            val was = state.load()
            if (state.compareAndSet(was, change(was))) return
        }
    }
}
