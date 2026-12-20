package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.BidiStream
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.io.StreamCode
import com.ditchoom.io.read
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * What every [StoppableReceiveStream] does: a stop is about the direction coming IN, and the peer sees it on its write, the
 * opposite side from a reset.
 *
 * - the peer's next write fails `PeerReset(code)`;
 * - our reads end from then on, as an end we chose (`End.ByUs`);
 * - our own send half goes on, and the peer still reads it;
 * - a stop after the peer already finished is a no-op: the peer's write still fails `WeFinished`.
 */
abstract class StoppableReceiveStreamContract<C : StreamCode, S>(
    private val factory: ContractFactory<StoppablePair<C, S>>,
) where S : BidiStream, S : StoppableReceiveStream<C> {
    @Test
    @JupiterTest
    fun theStopFailsThePeersWriteWithTheCode() =
        runTest {
            val pair = factory.create()
            pair.left.stop(pair.code(5))
            val failure = pair.right.write { writeText("too late") }.failureOrFail()
            assertEquals(pair.code(5).end, assertIs<End.PeerReset>(failure).code)
        }

    @Test
    @JupiterTest
    fun afterTheStopOurReadsEndByUs() =
        runTest {
            val pair = factory.create()
            pair.left.stop(pair.code(5))
            val seen = pair.left.read { readString() }.failureOrFail()
            assertIs<End.ByUs>(seen)
        }

    @Test
    @JupiterTest
    fun ourSendHalfGoesOn() =
        runTest {
            val pair = factory.create()
            pair.left.stop(pair.code(5))
            pair.left.write { writeText("still sending") }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            assertEquals("still sending", pair.right.readToEnd().text)
        }

    @Test
    @JupiterTest
    fun aStopAfterThePeerFinishedChangesNothing() =
        runTest {
            val pair = factory.create()
            pair.right.closeWrite().mustSucceed()
            assertSame(End.PeerFinished, pair.left.readToEnd().end)
            pair.left.stop(pair.code(5))
            assertSame(End.WeFinished, pair.right.write { writeText("late") }.failureOrFail())
        }
}
