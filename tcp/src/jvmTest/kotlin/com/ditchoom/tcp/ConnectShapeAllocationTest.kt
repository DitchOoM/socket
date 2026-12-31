@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The connect shape costs next to nothing over the long-lived form: a connect, one round trip and the close through the
 * self-closing block allocate at most [BLOCK_OVERHEAD_PER_CONNECT] more than the long-lived form closed by hand. The block
 * closes in a plain `finally`: every platform's close finishes under a cancel ([CloseUnderCancellationTests]), so it wraps
 * none in `withContext(NonCancellable)`, which cost ~1.3 KB a connect. Measured 2026-12-09 on the Mac JVM: block 41,510
 * and 41,522 B vs long-lived 41,350 and 41,285 B per connect (the minimum of 8 rounds of 50, two runs); with the wrapper
 * it was 43,616 vs 42,012. Bytes are counted on every thread (the dial and the I/O run on the loop's), the two forms
 * interleave round by round, and the middle one of [ROUNDS] is compared, so a one-off JIT compile or a GC thread's
 * bookkeeping in one round does not decide it. Both minimums are printed for the perf log.
 *
 * Both forms are held by the same owner (the process-wide standalone one), so the gate sees what the BLOCK adds. Against
 * `TcpConnection.connect`, which no owner holds, the block form read ~1,000 B a connect higher (2026-12-19, Mac and laptop JVM:
 * block 37,085 vs 36,088 B) and sat 27 B under the limit on one machine and 4 B over on another: ~700 B of the
 * difference is the owner's entry for a connection (OwnedTcp, its place, the end signal), which every owned connection pays,
 * with or without a block; the rest is the block (the `ran` frame, its outcome, the graceful-close ask). Both on the owner
 * (per-thread split, Test worker thread: 34,057 vs 34,489 B): ~470 B.
 */
class ConnectShapeAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun theBlockFormCostsNextToNothingOverTheLongLivedForm() =
        runBlocking {
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            val serving =
                launch { server.serve { readString(deadline = 5.seconds).let { text -> write { writeText(text) } }.orThrow() } }
            try {
                val port = server.port.number

                suspend fun block() {
                    connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext) {
                        write { writeText("ping") }.orThrow()
                        readString(deadline = 5.seconds)
                    }.orReturn { fail("no connection: $it") }
                }

                suspend fun longLived() {
                    val socket = standalone.connectTcp(Dial(LOOPBACK, port), ClientTls.Plaintext).orReturn { fail("no connection: $it") }
                    socket.write { writeText("ping") }.orThrow()
                    socket.readString(deadline = 5.seconds)
                    socket.close()
                }

                repeat(WARM_UP) {
                    block()
                    longLived()
                }
                // Every thread of the process, alternating the two forms in each round; phase 0 is the block form, 1 the long-lived one.
                val rounds =
                    AllocationWindows.phasesOn(AllocationWindows.ALL_THREADS, ROUNDS, 2) { round ->
                        round.measure(0) { repeat(CONNECTS) { block() } }
                        round.measure(1) { repeat(CONNECTS) { longLived() } }
                    }
                val blockBytes = rounds.all(0).map { it / CONNECTS }
                val longLivedBytes = rounds.all(1).map { it / CONNECTS }
                println(
                    "connect + round trip + close, bytes per connect: block min ${blockBytes.min()} $blockBytes, " +
                        "long-lived min ${longLivedBytes.min()} $longLivedBytes",
                )
                PerfEvidence.record(
                    ConnectShapeAllocationTest::class.java,
                    "connectShape",
                    "block bytes per connect",
                    blockBytes.min(),
                    "bytes",
                )
                PerfEvidence.record(
                    ConnectShapeAllocationTest::class.java,
                    "connectShape",
                    "long-lived bytes per connect",
                    longLivedBytes.min(),
                    "bytes",
                )
                // The middle round of each form, not the smallest: the smallest round of one form can be a lucky one
                // that the other form has no match for (what a race saves in one round), and two such rounds compare luck, not the forms.
                assertTrue(
                    blockBytes.sorted()[ROUNDS / 2] <= longLivedBytes.sorted()[ROUNDS / 2] + BLOCK_OVERHEAD_PER_CONNECT,
                    "the block form allocated more than $BLOCK_OVERHEAD_PER_CONNECT B per connect over the long-lived form: " +
                        "block $blockBytes, long-lived $longLivedBytes",
                )
            } finally {
                serving.cancel()
                server.stopAccepting()
            }
        }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val CONNECTS = 50
        const val LOOPBACK = "127.0.0.1"

        /**
         * The Outcome and the block, over the owned long-lived form: ~470 B measured on the Mac JVM (160 to 237 B before the owner
         * held connections, against an ownerless long-lived form); earlier, on macOS and Linux; 611 B between the minima on the Windows
         * JFR lane (run 48342897177, whose long-lived arm alone spread 1,058 B across rounds). Under the 1.3 KB that the
         * block's NonCancellable close wrapper cost, so its return is still caught.
         */
        const val BLOCK_OVERHEAD_PER_CONNECT = 1_024L
    }
}
