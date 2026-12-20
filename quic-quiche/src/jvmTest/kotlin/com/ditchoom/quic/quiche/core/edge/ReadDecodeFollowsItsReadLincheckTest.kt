@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The real [ReadHoldCell] ([HoldModel]) and the stream's real [FrameAsk] under every interleaving of the loop's pass that decodes
 * a receive's frame for the read it looked at ([HoldModel.drainsDecoding]), the cancellation of that read's job, and the receive
 * the caller makes next (a read whose question differs by its decoder). The next read parks only once the first was resumed, as a
 * caller makes its next read only after the first returned. The audit: whatever the ask holds is a frame the loop lent to the
 * read that asked for it, with the decoder of that read; a read the cancellation moved first has nothing published for it.
 */
abstract class ReadDecodeFollowsItsReadModel(
    /** The control: the loop decodes with, and publishes to, the ask the stream's latest read armed. */
    private val onSharedAsk: Boolean,
) {
    private val ask = FrameAsk()
    private val hold = HoldModel().also { it.holds(KEPT) }
    private val first = hold.parks(1, ask.ask(TagDecoder(1), ModelFraming, BOUND))
    private val nextRead = AtomicReference<HoldModel.ParkedRead?>(null)

    @Operation(nonParallelGroup = "reader")
    fun parksTheNextReceive() {
        // Only a caller whose first read came back makes the next one; then its answer is the first read's to have published.
        if (first.caller.resumed.load() == 0) return
        if (nextRead.load() != null) return
        nextRead.store(hold.parks(1, ask.ask(TagDecoder(2), ModelFraming, BOUND)))
    }

    @Operation(nonParallelGroup = "loop")
    fun drains() {
        hold.drainsDecoding(onSharedAsk)
    }

    @Operation(nonParallelGroup = "canceller")
    fun cancelsTheFirst() {
        hold.cancelledAt(first.waiting.epoch)
    }

    @Validate
    fun validate() {
        if (ask.answer == LoopAnswer.Decoded) {
            // The tag of the decoder whose frame the ask holds must be one the loop lent.
            val tag = ask.takeValue(TagDecoder(0))
            check(
                hold.lentDecoded.load() and (1 shl tag) != 0,
            ) { "the ask holds a frame decoded for a read the loop never lent it (tag $tag)" }
        }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(ReadDecodeFollowsItsReadSpec::class.java)
            .addCustomScenario {
                parallel {
                    thread { actor(ReadDecodeFollowsItsReadModel::parksTheNextReceive) }
                    thread { actor(ReadDecodeFollowsItsReadModel::drains) }
                    thread { actor(ReadDecodeFollowsItsReadModel::cancelsTheFirst) }
                }
            }.threads(3)
            .actorsPerThread(1)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(20))
            .invocationsPerIteration(LincheckBudget.scaled(5_000))

    private companion object {
        const val KEPT = 3
        const val BOUND = 64
    }
}

class ReadDecodeFollowsItsReadSpec {
    fun parksTheNextReceive() = Unit

    fun drains() = Unit

    fun cancelsTheFirst() = Unit
}

class ReadDecodeFollowsItsReadLincheckTest : ReadDecodeFollowsItsReadModel(onSharedAsk = false) {
    @Test
    fun aFrameDecodedByTheLoopIsPublishedOnlyToTheReadItWasDecodedFor() {
        options().check(this::class)
    }
}

/** The control: a decode on the shared ask reaches a read the loop never lent the frame to. The model must catch it. */
class ReadDecodeOnTheSharedAskLincheckTest : ReadDecodeFollowsItsReadModel(onSharedAsk = true) {
    @Test
    fun theModelCatchesAFrameDecodedForAReadThatNeverGotIt() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}
