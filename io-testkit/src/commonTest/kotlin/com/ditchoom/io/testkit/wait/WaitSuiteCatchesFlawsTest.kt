@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The suite on the model: a protocol that does as its rule says passes every scenario, and each flaw is red where it should be. */
class ModelWaitTests : WaitSuite(ModelWait(Flaw.None))

/** A model that documents "since the last byte" and starts again with every piece: every scenario is computed for that rule. */
class ModelSinceByteWaitTests :
    WaitSuite(
        ModelWait(
            Flaw.RestartsWithEveryPiece,
            rule = WaitRule.SinceProgress(setOf(Progress.AnyByte)),
            documented = Documented.Stated("the model", "a read may wait the deadline without a byte arriving"),
        ),
    )

/** A model that documents "since the last whole frame" and starts again with every frame that carried nothing. */
class ModelSinceFrameWaitTests :
    WaitSuite(
        ModelWait(
            Flaw.RestartsWithEveryEmptyFrame,
            rule = WaitRule.SinceProgress(setOf(Progress.WholePiece)),
            documented = Documented.Stated("the model", "a read waits the deadline from the last whole frame"),
        ),
    )

class WaitSuiteCatchesFlawsTest {
    private suspend fun kotlinx.coroutines.test.TestScope.red(
        flaw: Flaw,
        vararg scenarios: WaitScenario,
    ): Set<WaitScenario> {
        val suite = object : WaitSuite(ModelWait(flaw)) {}
        return scenarios
            .filter { scenario -> with(suite) { verify(scenario) }.isNotEmpty() }
            .toSet()
    }

    private val all =
        arrayOf(
            WaitScenario.Silence,
            WaitScenario.DripJustBefore,
            WaitScenario.NothingJustBefore("empty frame"),
            WaitScenario.NothingJustBefore("unknown frame"),
            WaitScenario.WholeButLast,
            WaitScenario.TheEndNeverComes,
            WaitScenario.AlreadyThere,
            WaitScenario.CancelledKeepsWhatCame,
            WaitScenario.DeadlineKeepsWhatCame,
            WaitScenario.SameTurn,
        )

    @Test
    fun aReadWithNoFlawIsRightInEveryScenario() = runTest { assertEquals(emptySet(), red(Flaw.None, *all)) }

    @Test
    fun aWaitThatStartsAgainWithEveryPieceIsRedWhereHttp3WasRed() =
        runTest {
            val red = red(Flaw.RestartsWithEveryPiece, *all)
            assertTrue(WaitScenario.DripJustBefore in red, "the answer a byte at a time: $red")
            assertTrue(WaitScenario.NothingJustBefore("empty frame") in red, "pieces that carry nothing: $red")
            assertTrue(WaitScenario.NothingJustBefore("unknown frame") in red, "pieces that carry nothing: $red")
        }

    @Test
    fun aWaitThatStartsAgainWithEveryEmptyFrameIsRedOnlyWhereFramesCarryNothing() =
        runTest {
            assertEquals(
                setOf(WaitScenario.NothingJustBefore("empty frame"), WaitScenario.NothingJustBefore("unknown frame")),
                red(Flaw.RestartsWithEveryEmptyFrame, *all),
            )
        }

    @Test
    fun aCancelThatDropsWhatWasHeldIsRed() =
        runTest {
            assertEquals(setOf(WaitScenario.CancelledKeepsWhatCame), red(Flaw.LosesWhatWasHeldOnCancel, *all))
        }

    /** Also for a protocol whose byte comes before its deadline, where the turn of the last byte says nothing of it. */
    @Test
    fun aDeadlineThatDropsWhatWasHeldIsRed() =
        runTest {
            assertEquals(setOf(WaitScenario.DeadlineKeepsWhatCame), red(Flaw.LosesWhatWasHeldOnDeadline, *all))
        }

    @Test
    fun aZeroDeadlineThatPassesBeforeItLooksIsRed() =
        runTest {
            assertEquals(setOf(WaitScenario.AlreadyThere), red(Flaw.LooksAtTheClockBeforeWhatIsThere, *all))
        }

    @Test
    fun aByteDueWithTheDeadlineThatIsTooLateIsRed() =
        runTest {
            assertEquals(setOf(WaitScenario.SameTurn), red(Flaw.DeadlineBeforeTheByte, *all))
        }

    @Test
    fun aByteDueWithTheDeadlineThatTheNextReadGetsIsRightForADeadlineFirstProtocol() =
        runTest {
            val suite = object : WaitSuite(ModelWait(Flaw.DeadlineBeforeTheByte, tie = Tie.DeadlineFirst)) {}
            assertEquals(emptyList(), with(suite) { verify(WaitScenario.SameTurn) })
        }

    @Test
    fun aReadThatAnswersWithAPartIsRed() = runTest { assertTrue(WaitScenario.WholeButLast in red(Flaw.AnswersWithAPart, *all)) }

    @Test
    fun aDeviationIsPinnedAndTheSuiteFailsWhenItChanges() =
        runTest {
            val piece = WaitScenario.NothingJustBefore("empty frame")

            // 20 pieces each 9.999 s apart: the last at 199.98 s, and the wait ends 10 s after it.
            fun pinned(at: Duration) =
                Deviation("the model starts again with every empty frame", listOf(Observation(Observation.Kind.Passed, at)))
            val right =
                object : WaitSuite(
                    ModelWait(
                        Flaw.RestartsWithEveryEmptyFrame,
                        deviations =
                            mapOf(
                                piece to pinned(209_980.milliseconds),
                            ),
                    ),
                ) {}
            assertEquals(emptyList(), with(right) { verify(piece) })
            val stale = object : WaitSuite(ModelWait(Flaw.RestartsWithEveryEmptyFrame, deviations = mapOf(piece to pinned(50.seconds)))) {}
            assertTrue(with(stale) { verify(piece) }.single().contains("now"))
            val cured = object : WaitSuite(ModelWait(Flaw.None, deviations = mapOf(piece to pinned(209_980.milliseconds)))) {}
            assertTrue(with(cured) { verify(piece) }.single().contains("remove the pin"))
        }

    @Test
    fun aDocumentationThatSaysNothingOfItsRuleIsRed() =
        runTest {
            val suite = object : WaitSuite(ModelWait(Flaw.None, documented = Documented.Stated("the model", "reads things"))) {}
            assertEquals(1, with(suite) { verify(WaitScenario.DocumentedRule) }.size)
        }

    @Test
    fun expectedTracesFollowTheRule() {
        val script =
            PeerScript(listOf(TimedPiece(9.seconds, listOf(1), PieceKind.Head), TimedPiece(18.seconds, listOf(2), PieceKind.Last)))
        val one = expectedTrace(WaitRule.OneEndInAll, Tie.BytesFirst, script, listOf(WaitStep.Read(10.seconds)))
        val since =
            expectedTrace(WaitRule.SinceProgress(setOf(Progress.AnyByte)), Tie.BytesFirst, script, listOf(WaitStep.Read(10.seconds)))
        assertEquals(listOf(Observation(Observation.Kind.Passed, 10.seconds)), one)
        assertEquals(listOf(Observation(Observation.Kind.Answered, 18.seconds)), since)
        val onTheDot = PeerScript(listOf(TimedPiece(10.seconds, listOf(2), PieceKind.Last)))
        assertEquals(
            listOf(Observation(Observation.Kind.Answered, 10.seconds)),
            expectedTrace(WaitRule.OneEndInAll, Tie.BytesFirst, onTheDot, listOf(WaitStep.Read(10.seconds))),
        )
        assertEquals(
            listOf(Observation(Observation.Kind.Passed, 10.seconds)),
            expectedTrace(WaitRule.OneEndInAll, Tie.DeadlineFirst, onTheDot, listOf(WaitStep.Read(10.seconds))),
        )
    }
}
