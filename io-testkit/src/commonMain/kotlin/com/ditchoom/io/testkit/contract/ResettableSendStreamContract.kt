package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ResettableSendStream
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
 * What every [ResettableSendStream] does: a reset is about the direction it is called on, and the peer sees it on its read.
 *
 * - the peer's read ends `PeerReset(code)` at once, the bytes it had not read are not delivered;
 * - our writes then fail `WeReset(code)`;
 * - the other direction of the stream goes on, and resetting twice keeps the first code.
 *
 * A carrier whose `reset` is anything else (it ends both directions, it is a close) fails here, which is the point: TCP is not
 * resettable and has no such half.
 */
abstract class ResettableSendStreamContract<C : StreamCode, S>(
    private val factory: ContractFactory<ResettablePair<C, S>>,
) where S : BidiStream, S : ResettableSendStream<C> {
    @Test
    @JupiterTest
    fun theResetEndsThePeersReadAtOnceWithTheCode() =
        runTest {
            val pair = factory.create()
            pair.left.write { writeText("never read") }.mustSucceed()
            pair.left.reset(pair.code(7))
            val seen = pair.right.read { readString() }.failureOrFail()
            val reset = assertIs<End.PeerReset>(seen)
            assertEquals(pair.code(7).end, reset.code)
        }

    @Test
    @JupiterTest
    fun afterTheResetOurWritesFailWeReset() =
        runTest {
            val pair = factory.create()
            pair.left.reset(pair.code(9))
            val failure = pair.left.write { writeText("late") }.failureOrFail()
            assertEquals(pair.code(9).end, assertIs<End.WeReset>(failure).code)
        }

    @Test
    @JupiterTest
    fun theOtherDirectionGoesOn() =
        runTest {
            val pair = factory.create()
            pair.left.reset(pair.code(3))
            pair.right.write { writeText("pong") }.mustSucceed()
            pair.right.closeWrite().mustSucceed()
            val read = pair.left.readToEnd()
            assertEquals("pong", read.text)
            assertSame(End.PeerFinished, read.end)
        }

    @Test
    @JupiterTest
    fun resettingTwiceKeepsTheFirstCode() =
        runTest {
            val pair = factory.create()
            pair.left.reset(pair.code(1))
            pair.left.reset(pair.code(2))
            val seen = pair.right.read { readString() }.failureOrFail()
            assertEquals(pair.code(1).end, assertIs<End.PeerReset>(seen).code)
        }
}
