package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.BidiStream
import com.ditchoom.io.SendStream
import com.ditchoom.io.StoppableReceiveStream
import com.ditchoom.io.StreamCode
import com.ditchoom.io.read
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * What every [StoppableReceiveStream] does: a stop is about the direction coming IN, and the peer sees it on its write, the
 * opposite side from a reset.
 *
 * - the peer's writes fail `PeerReset(code)` once the stop reached it (across a network that is after transit, so the contract
 *   writes until the failure comes and never expects it at once);
 * - our reads end `WeClosed(code)` from then on, whatever the carrier (`WeReset` is what our own writes end with after a reset);
 * - our own send half goes on, and the peer still reads it;
 * - a stop after the peer already finished is a no-op: the peer's write still fails `WeFinished`.
 */
abstract class StoppableReceiveStreamContract<C : StreamCode, S>(
    private val factory: ContractFactory<StoppablePair<C, S>>,
) where S : BidiStream, S : StoppableReceiveStream<C> {
    @Test
    @JupiterTest
    fun theStopFailsThePeersWriteWithTheCode() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.stop(pair.code(5))
            // The stop is awaited as an event: writes are accepted until it reaches the peer, and the first that fails is the answer.
            val failure = pair.right.writeUntilItFails()
            assertEquals(pair.code(5).end, assertIs<End.PeerReset>(failure).code)
        }

    @Test
    @JupiterTest
    fun afterTheStopOurReadsEndByUs() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.stop(pair.code(5))
            val seen = pair.left.read { readString() }.failureOrFail()
            assertEquals(pair.code(5).end, assertIs<End.WeClosed>(seen).code)
        }

    @Test
    @JupiterTest
    fun ourSendHalfGoesOn() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.left.stop(pair.code(5))
            pair.left.write { writeText("still sending") }.mustSucceed()
            pair.left.closeWrite().mustSucceed()
            assertEquals("still sending", pair.right.readToEnd().text)
        }

    @Test
    @JupiterTest
    fun aStopAfterThePeerFinishedChangesNothing() =
        runContractTest(factory) {
            val pair = factory.create()
            pair.right.closeWrite().mustSucceed()
            assertSame(End.PeerFinished, pair.left.readToEnd().end)
            pair.left.stop(pair.code(5))
            assertSame(End.WeFinished, pair.right.write { writeText("late") }.failureOrFail())
        }
}

/** Writes one byte at a time until a write fails, and answers that failure: what the peer's stop turns the next write into. */
private suspend fun SendStream.writeUntilItFails(): Failure {
    while (true) {
        write { writeByte(1) }.orReturn { return it }
        yield()
    }
}
