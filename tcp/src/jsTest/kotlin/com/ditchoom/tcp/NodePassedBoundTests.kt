package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.testkit.contract.MessageShape
import com.ditchoom.io.testkit.contract.writeMessage
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.testkit.contract.TcpPair
import com.ditchoom.transport.isNodeJs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A write on Node whose bound passes before Node was given any of it leaves the connection as it was: the peer never hears of it, and reads
 * what is written after it and then a clean end. Plain and over TLS, in every shape a message is handed over in.
 */
class NodePassedBoundTests {
    @Test
    fun aBoundThatHadPassedAtTheCallLeavesTheConnectionAsItWas() =
        eachPair { pair, shape ->
            val refused = pair.client.writeMessage('a', SMALL, shape, Deadline.Within(Duration.ZERO))
            assertTrue(refused.fold({ false }, { true }), "a write with no time left goes nowhere")
            val going =
                async(start = CoroutineStart.UNDISPATCHED) {
                    pair.client.writeMessage('b', SMALL, shape).orFail("the next write")
                    pair.client.closeWrite().orFail("the finish")
                }
            assertEquals(listOf('b' to SMALL.inWholeBytes), pair.accepted.heardToTheEnd())
            going.await()
        }

    /** The peer reads nothing until the bound has passed, so the first write stays parked and the second one waits behind it, on any machine. */
    @Test
    fun aBoundThatPassesInTheQueueLeavesTheConnectionAsItWas() =
        eachPair { pair, shape ->
            val parked = async(start = CoroutineStart.UNDISPATCHED) { pair.client.writeMessage('a', LONG, MessageShape.OneBuffer) }
            val behind = pair.client.writeMessage('b', SMALL, shape, Deadline.Within(20.milliseconds))
            assertTrue(behind.fold({ false }, { true }), "a write behind a parked one ran out of time")
            assertTrue(parked.isActive, "the first write still waits for the peer")
            val going =
                async(start = CoroutineStart.UNDISPATCHED) {
                    parked.await().orFail("the first write")
                    pair.client.writeMessage('c', SMALL, shape).orFail("the next write")
                    pair.client.closeWrite().orFail("the finish")
                }
            assertEquals(listOf('a' to LONG.inWholeBytes, 'c' to SMALL.inWholeBytes), pair.accepted.heardToTheEnd())
            going.await()
        }

    private fun eachPair(case: suspend CoroutineScope.(TcpPair, MessageShape) -> Unit) =
        runTestNoTimeSkipping {
            // A browser has no TCP socket to write to.
            if (!isNodeJs) return@runTestNoTimeSkipping
            for (tls in listOf(false, true)) {
                for (shape in MessageShape.entries) {
                    val pairs = LoopbackPairs(tls)
                    try {
                        val pair = pairs.create()
                        coroutineScope { case(pair, shape) }
                    } catch (e: Throwable) {
                        throw AssertionError("$shape, tls=$tls: ${e.message}", e)
                    } finally {
                        pairs.dispose()
                    }
                }
            }
        }

    private fun Outcome<Unit, Failure>.orFail(what: String) = fold({ }, { throw AssertionError("$what failed: $it") })

    /** The letters this end reads with how many of each came, once the peer's clean end came after them. */
    private suspend fun TcpConnection.heardToTheEnd(): List<Pair<Char, Long>> {
        val runs = ArrayList<Pair<Char, Long>>()
        while (true) {
            val ended =
                read {
                    var rest = readString()
                    while (rest.isNotEmpty()) {
                        val next = rest.trimStart(rest[0])
                        val before = runs.lastOrNull()?.takeIf { it.first == rest[0] }
                        if (before != null) runs.removeAt(runs.size - 1)
                        runs += rest[0] to (before?.second ?: 0L) + rest.length - next.length
                        rest = next
                    }
                }.fold({ false }, {
                    assertEquals<Any>(End.PeerFinished, it, "after $runs")
                    true
                })
            if (ended) return runs
        }
    }

    private companion object {
        val SMALL: ByteCount = 64.KiB

        /** More than the kernel's buffers on both sides take while the peer reads nothing. */
        val LONG: ByteCount = 12.MiB
    }
}
