@file:OptIn(ExperimentalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.testkit.JupiterTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * "A wait has one end": the scenarios in which a wait that starts again with every piece that arrives passes its deadline many times over,
 * played against one protocol's read, each on the hand clock.
 *
 * ```
 * class MyWaitTests : WaitSuite(MyProtocolWait)
 * ```
 *
 * The protocol gives a [WaitSubject]: its documented rule, its bytes and how to open a read. The suite checks that the rule holds in every
 * scenario below, that a scenario that does not hold is pinned as a deviation with its reason (and that the pin is still true), and that the
 * documentation states its rule. Every test prints one `WAITKIT` line per scenario (`protocol | scenario | what happened | verdict`), the
 * rows of the table a report is made from.
 *
 * Each test runs the rows of its scenario and fails with all of them that failed.
 */
@ExperimentalIoApi
public abstract class WaitSuite(
    private val subject: WaitSubject,
) {
    @Test
    @JupiterTest
    fun theDocumentationStatesItsRule(): TestResult = runTest { assertNoFailures(verify(WaitScenario.DocumentedRule)) }

    @Test
    @JupiterTest
    fun aPeerThatSendsNothingPassesTheDeadlineOnce(): TestResult = runTest { assertNoFailures(verify(WaitScenario.Silence)) }

    @Test
    @JupiterTest
    fun theAnswerOneByteAtATimeEachJustBeforeTheDeadline(): TestResult = runTest { assertNoFailures(verify(WaitScenario.DripJustBefore)) }

    @Test
    @JupiterTest
    fun piecesThatCarryNothingEachJustBeforeTheDeadline(): TestResult =
        runTest {
            val failures =
                if (subject.wire.nothing.isEmpty()) {
                    report("no piece that carries nothing", "n/a", "the protocol has none")
                    emptyList()
                } else {
                    subject.wire.nothing.keys
                        .flatMap { verify(WaitScenario.NothingJustBefore(it)) }
                }
            assertNoFailures(failures)
        }

    @Test
    @JupiterTest
    fun aMessageWholeButForItsLastByteIsNotAnswered(): TestResult = runTest { assertNoFailures(verify(WaitScenario.WholeButLast)) }

    @Test
    @JupiterTest
    fun theEndThatNeverComesIsWaitedForFromTheCallThatAsks(): TestResult =
        runTest { assertNoFailures(verify(WaitScenario.TheEndNeverComes)) }

    @Test
    @JupiterTest
    fun whatIsThereAlreadyIsTakenWithAZeroDeadline(): TestResult = runTest { assertNoFailures(verify(WaitScenario.AlreadyThere)) }

    @Test
    @JupiterTest
    fun aCancelledWaitLeavesWhatCameForTheNextRead(): TestResult = runTest { assertNoFailures(verify(WaitScenario.CancelledKeepsWhatCame)) }

    @Test
    @JupiterTest
    fun aWaitWhoseDeadlinePassesLeavesWhatCameForTheNextRead(): TestResult =
        runTest { assertNoFailures(verify(WaitScenario.DeadlineKeepsWhatCame)) }

    @Test
    @JupiterTest
    fun aDeadlineThatPassesInTheTurnOfTheLastByte(): TestResult = runTest { assertNoFailures(verify(WaitScenario.SameTurn)) }

    @Test
    @JupiterTest
    fun ourSideThatStopsReadingForLongerThanTheWaitEndsNothing(): TestResult =
        runTest { assertNoFailures(verify(WaitScenario.OurSideStops)) }

    /** The scenarios a subject says it cannot be asked on this side's account, by why. */
    private val cannotAsk: Map<WaitScenario, String> =
        when (val stop = subject.readsStop) {
            ReadsStop.Played -> emptyMap()
            is ReadsStop.Cannot -> mapOf(WaitScenario.OurSideStops to stop.why)
        }

    private fun assertNoFailures(failures: List<String>) {
        assertTrue(failures.isEmpty(), "${subject.name}:\n" + failures.joinToString("\n"))
    }

    private fun report(
        scenario: String,
        happened: String,
        verdict: String,
    ) {
        println("WAITKIT | ${subject.name} | $scenario | $happened | $verdict")
    }

    /** The failures of [scenario] against the subject, each one line; empty when it holds, is pinned and the pin is true, or cannot be asked. */
    public suspend fun TestScope.verify(scenario: WaitScenario): List<String> {
        val label = describe(scenario)
        val never = if (subject.reads == Reads.OnePerConnection) NEEDS_MANY_READS[scenario] else null
        (subject.notApplicable[scenario] ?: never ?: cannotAsk[scenario])?.let {
            report(label, "n/a", "not applicable: $it")
            return emptyList()
        }
        if (scenario == WaitScenario.DocumentedRule) return verifyDocumentation()
        val plays = plansOf(scenario)
        val failures = ArrayList<String>()
        val happened = ArrayList<Observation>()
        val wanted = ArrayList<Observation>()
        for (plan in plays) {
            wanted +=
                when (val said = plan.wanted) {
                    Wanted.ByTheRule -> expectedTrace(subject.rule, subject.tie, plan.script, plan.steps)
                    is Wanted.Said -> said.trace
                }
            happened += play(plan)
        }
        val pinned = subject.deviations[scenario]
        val holds = happened == wanted
        when {
            pinned == null && holds -> report(label, "$happened", "RIGHT")
            pinned == null -> {
                report(label, "$happened", "WRONG: wanted $wanted")
                failures += "$label: ${subject.rule} wants $wanted, the protocol does $happened"
            }
            holds -> {
                report(label, "$happened", "PIN STALE: it holds now")
                failures += "$label: pinned as a deviation (${pinned.reason}) but it holds now: remove the pin"
            }
            happened != pinned.trace -> {
                report(label, "$happened", "DEVIATION CHANGED: pinned ${pinned.trace}")
                failures += "$label: pinned as ${pinned.trace} (${pinned.reason}), now $happened, the rule wants $wanted"
            }
            else -> report(label, "$happened", "DEVIATION: ${pinned.reason}; the rule wants $wanted")
        }
        return failures
    }

    private fun verifyDocumentation(): List<String> {
        val label = describe(WaitScenario.DocumentedRule)
        return when (val what = subject.documented) {
            is Documented.Stated -> {
                val said = what.quote.lowercase()
                val states = what.quote.isNotBlank() && subject.rule.vocabulary().any { it in said }
                report(
                    label,
                    "${what.where}: \"${what.quote}\"",
                    if (states) "RIGHT (held open by: ${subject.rule.heldOpenBy()})" else "WRONG: says nothing of ${subject.rule}",
                )
                if (states) {
                    emptyList()
                } else {
                    listOf(
                        "$label: ${what.where} does not say how the wait is counted (${subject.rule}): \"${what.quote}\"",
                    )
                }
            }
            is Documented.NotStated -> {
                report(label, "${what.where}: not stated", "DEVIATION: ${what.why}")
                if (what.why.isBlank()) listOf("$label: a documentation that does not say gives its reason") else emptyList()
            }
        }
    }

    private class Plan(
        val script: PeerScript,
        val steps: List<WaitStep>,
        /** What the scenario says happens, where the rule alone does not say it. */
        val wanted: Wanted = Wanted.ByTheRule,
    )

    private sealed interface Wanted {
        data object ByTheRule : Wanted

        class Said(
            val trace: List<Observation>,
        ) : Wanted
    }

    private fun plansOf(scenario: WaitScenario): List<Plan> {
        val wire = subject.wire
        val deadline = subject.deadline
        val gap = deadline - EPSILON
        val last = wire.answer.size - 1

        fun part(i: Int): PieceKind = if (i >= wire.contentFrom) PieceKind.Content else PieceKind.Head

        // What begins the wait goes first, at once: the scenario's own pieces are after it.
        val lead = if (wire.lead == 0) emptyList() else listOf(TimedPiece(Duration.ZERO, wire.answer.take(wire.lead), part(0)))
        val rest = wire.answer.drop(wire.lead)
        val first = wire.lead // the index in the answer of the first of [rest]

        fun plan(
            pieces: List<TimedPiece>,
            vararg steps: WaitStep,
        ) = Plan(PeerScript(lead + pieces), steps.toList())
        return when (scenario) {
            WaitScenario.Silence -> listOf(plan(emptyList(), WaitStep.Read(deadline)))
            WaitScenario.DripJustBefore ->
                listOf(
                    plan(
                        rest.mapIndexed { i, b ->
                            TimedPiece(
                                gap * (i + 1),
                                listOf(b),
                                if (first + i ==
                                    last
                                ) {
                                    PieceKind.Last
                                } else {
                                    part(first + i)
                                },
                            )
                        },
                        WaitStep.Read(deadline),
                    ),
                )
            is WaitScenario.NothingJustBefore -> {
                val bytes = wire.nothing.getValue(scenario.piece)
                listOf(
                    plan(List(NOTHINGS) { TimedPiece(gap * (it + 1), bytes, PieceKind.Nothing(scenario.piece)) }, WaitStep.Read(deadline)),
                )
            }
            WaitScenario.WholeButLast ->
                listOf(
                    plan(
                        listOfNotNull(if (rest.size > 1) TimedPiece(Duration.ZERO, rest.dropLast(1), part(first)) else null),
                        WaitStep.Read(deadline),
                    ),
                )
            WaitScenario.TheEndNeverComes ->
                listOf(
                    Plan(
                        PeerScript(listOf(TimedPiece(Duration.ZERO, wire.answer, PieceKind.Last))),
                        listOf(WaitStep.Read(deadline), WaitStep.Read(deadline)),
                    ),
                )
            WaitScenario.AlreadyThere -> {
                val nothing = wire.nothing.entries.firstOrNull()
                val there =
                    listOfNotNull(nothing?.let { TimedPiece(Duration.ZERO, it.value, PieceKind.Nothing(it.key)) }) +
                        TimedPiece(Duration.ZERO, wire.answer, PieceKind.Last)
                listOf(
                    Plan(PeerScript(there), listOf(WaitStep.Read(Duration.ZERO))),
                    Plan(PeerScript(lead), listOf(WaitStep.Read(Duration.ZERO))),
                )
            }
            WaitScenario.CancelledKeepsWhatCame ->
                listOf(
                    plan(inTwo(rest, 3.seconds, part(first)), WaitStep.Cancelled(deadline, 2.seconds), WaitStep.Read(deadline)),
                )
            // The part comes a second into the first read, whose wait has then at most that second more under any rule.
            WaitScenario.DeadlineKeepsWhatCame ->
                listOf(
                    plan(inTwo(rest, deadline + 3.seconds, part(first)), WaitStep.Read(deadline), WaitStep.Read(deadline)),
                )
            WaitScenario.SameTurn ->
                listOf(
                    plan(
                        listOfNotNull(
                            if (rest.size > 1) TimedPiece(Duration.ZERO, rest.dropLast(1), part(first)) else null,
                            TimedPiece(deadline, listOf(wire.answer[last]), PieceKind.Last),
                        ),
                        // Whoever the byte went to, it was not lost: what is not answered is there for the next read.
                        *(
                            if (subject.reads == Reads.Many) {
                                arrayOf(WaitStep.Read(deadline), WaitStep.Read(Duration.ZERO))
                            } else {
                                arrayOf(WaitStep.Read(deadline))
                            }
                        ),
                    ),
                )
            WaitScenario.OurSideStops -> {
                // Our side stops one second into the wait and stays stopped far longer than any wait; the peer has done nothing wrong.
                val from = 1.seconds
                val stopped = deadline * 5
                val until = from + stopped
                val spans = listOf(ReadsStopped(from, until))
                // What is left of the wait after the stop is the deadline less the second that ran before it.
                val left = deadline - from
                val inTime = until + left - 1.seconds
                listOf(
                    Plan(
                        PeerScript(lead + TimedPiece(inTime, rest, PieceKind.Last), spans),
                        listOf(WaitStep.Read(deadline)),
                        Wanted.Said(listOf(Observation(Observation.Kind.Answered, inTime))),
                    ),
                    Plan(
                        PeerScript(lead, spans),
                        listOf(WaitStep.Read(deadline)),
                        Wanted.Said(listOf(Observation(Observation.Kind.Passed, until + left))),
                    ),
                )
            }
            WaitScenario.DocumentedRule -> emptyList()
        }
    }

    /** The first half of [answer] a second in, and the rest at [then]. */
    private fun inTwo(
        answer: List<Int>,
        then: Duration,
        kind: PieceKind,
    ): List<TimedPiece> {
        val half = answer.size / 2
        val head = if (half == 0) emptyList() else listOf(TimedPiece(1.seconds, answer.take(half), kind))
        return head + TimedPiece(then, answer.drop(half), PieceKind.Last)
    }

    /** Plays one plan on a fresh reader and answers what each read came to. */
    private suspend fun TestScope.play(plan: Plan): List<Observation> {
        val origin = testScheduler.currentTime
        val reader = with(subject) { open(plan.script) }
        runCurrent()
        val got = ArrayList<Observation>()

        fun at() = (testScheduler.currentTime - origin).milliseconds
        for (step in plan.steps) {
            when (step) {
                is WaitStep.Read -> got += observe(reader.read(step.deadline), at())
                is WaitStep.Cancelled -> {
                    val reading = launch { reader.read(step.deadline) }
                    delay(step.at - at())
                    reading.cancelAndJoin()
                }
            }
        }
        coroutineContext.job.cancelChildren()
        return got
    }

    private fun observe(
        answer: WaitAnswer,
        at: Duration,
    ): Observation =
        when (answer) {
            is WaitAnswer.Answered ->
                Observation(if (answer.content == subject.wire.content) Observation.Kind.Answered else Observation.Kind.WrongContent, at)
            WaitAnswer.Passed -> Observation(Observation.Kind.Passed, at)
            is WaitAnswer.Ended -> Observation(Observation.Kind.Ended, at)
        }

    private fun describe(scenario: WaitScenario): String =
        when (scenario) {
            WaitScenario.Silence -> "the peer sends nothing"
            WaitScenario.DripJustBefore -> "one byte at a time, each just before D"
            is WaitScenario.NothingJustBefore -> "pieces that carry nothing (${scenario.piece}), each just before D"
            WaitScenario.WholeButLast -> "a message whole but for its last byte"
            WaitScenario.TheEndNeverComes -> "the answer, then the end never comes"
            WaitScenario.AlreadyThere -> "what is there already, with a zero deadline"
            WaitScenario.CancelledKeepsWhatCame -> "cancelled, the next read gets what was held"
            WaitScenario.DeadlineKeepsWhatCame -> "the deadline passes, the next read gets what was held"
            WaitScenario.SameTurn -> "the deadline passes in the turn of the last byte"
            WaitScenario.OurSideStops -> "our side stops reading for longer than D and goes on"
            WaitScenario.DocumentedRule -> "the documentation states the rule"
        }

    private companion object {
        val NEEDS_MANY_READS =
            mapOf(
                WaitScenario.TheEndNeverComes to "the wait is a setting of the connection: one read is one connection",
                WaitScenario.AlreadyThere to "the wait is a setting of the connection: it has no zero deadline",
                WaitScenario.CancelledKeepsWhatCame to "the wait is a setting of the connection: no caller leaves a read to ask again",
                WaitScenario.DeadlineKeepsWhatCame to "the wait is a setting of the connection: no read follows the one it ended",
            )
        val EPSILON = 1.milliseconds
        const val NOTHINGS = 20
    }
}
