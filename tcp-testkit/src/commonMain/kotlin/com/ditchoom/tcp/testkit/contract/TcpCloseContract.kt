@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.queue
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.tcp.TcpUnfinished
import com.ditchoom.transport.Counted
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * What `TcpConnection.close(within)` says, the same on every engine (RFC 9293 section 3.6 for the graceful end): one report type,
 * [ShutdownReport], and these answers.
 *
 * | case | report |
 * |---|---|
 * | the peer read everything | `Clean.Confirmed` where the engine sees what arrived ([CloseSees.Arrivals]); `Clean.HandedOver(1)` where it never does ([CloseSees.Never]); either where it may ([CloseSees.MayNot], where the kernel's queue may still hold the last bytes: an entry with `notSent = 0`); never bytes that are unsent |
 * | the peer never reads, and the limit passes | `Incomplete`, an entry whose why is `LimitReached` and which says something is missing |
 * | `abort()` while the close waits | `Incomplete`, an entry whose why is `Immediate` |
 * | the peer resets while the close waits, with bytes owed | `Incomplete`, `PeerGone(PeerReset)`, and the bytes owed |
 * | the peer resets, nothing of ours owed | `Incomplete`, `PeerGone(PeerReset)`, `notSent = 0` |
 * | the connection breaks while the close waits | `Incomplete`, `PeerGone` with the end the break gave ([TcpCloseRig.brokenEnds]) |
 *
 * An engine runs it with a [TcpCloseRig]: [RealEngineRig] over its pairs, or a fake's own.
 */
abstract class TcpCloseContract(
    private val rig: TcpCloseRig,
) {
    @Test
    fun aPeerThatReadEverythingLeavesNothingMissingAndNeverAnEntry() =
        rig.run { pairs ->
            val pair = pairs.create()
            pair.client.write { writeText("last words") }.mustSucceed()
            val closing = async { pair.client.close(Duration.INFINITE) }
            val read = pair.accepted.readToEnd()
            assertEquals("last words", read.text)
            pair.accepted.close(Duration.INFINITE).let { }
            val report = closing.await()
            assertNothingMissing(report, "the peer read everything")
        }

    @Test
    fun aPeerThatNeverReadsHoldsTheCloseUntilItsLimitAndTheReportSaysWhatWasCut() =
        rig.run { pairs ->
            val pair = pairs.create()
            val owed = owedToAPeerThatNeverReads(pair)
            val report = assertIs<ShutdownReport.Incomplete>(pair.client.close(300.milliseconds), "the limit passed with bytes owed")
            assertEquals(1, report.unfinished.size, "an entry for what was owed when the limit passed: $report")
            val entry = assertIs<TcpUnfinished>(report.unfinished.single())
            assertSame(UnfinishedWhy.LimitReached, entry.why)
            assertSomethingMissing(entry)
            pair.client.abort()
            owed.cancel()
        }

    @Test
    fun anAbortWhileTheCloseWaitsEndsItAndItSaysItWasCut() =
        rig.run { pairs ->
            val pair = pairs.create()
            val owed = owedToAPeerThatNeverReads(pair)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { pair.client.close(Duration.INFINITE) }
            yield()
            pair.client.abort()
            val report = assertIs<ShutdownReport.Incomplete>(closing.await())
            assertSame(UnfinishedWhy.Immediate, report.unfinished.single().why)
            owed.cancel()
        }

    @Test
    fun aPeerThatResetsWhileTheCloseWaitsWithBytesOwedIsPeerGoneWithTheEnd() =
        rig.run { pairs ->
            val pair = pairs.create()
            val owed = owedToAPeerThatNeverReads(pair)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { pair.client.close(Duration.INFINITE) }
            yield()
            pair.accepted.abort()
            val report = assertIs<ShutdownReport.Incomplete>(closing.await(), "a peer that is gone is never a clean end")
            val gone = assertIs<UnfinishedWhy.PeerGone>(report.unfinished.single().why)
            assertIs<End.PeerReset>(gone.end)
            owed.cancel()
        }

    @Test
    fun aPeerThatResetsWhileTheCloseWaitsWithNothingOwedIsStillPeerGoneAndSaysNothingWasUnsent() =
        rig.run { pairs ->
            val pair = pairs.create()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { pair.client.close(Duration.INFINITE) }
            yield()
            pair.accepted.abort()
            when (rig.drains) {
                CloseDrains.UntilThePeersEnd -> {
                    val report =
                        assertIs<ShutdownReport.Incomplete>(closing.await(), "a peer that is gone is never a clean end, nor only unseen")
                    assertEquals(1, report.unfinished.size, "an entry for the peer that is gone: $report")
                    val entry = assertIs<TcpUnfinished>(report.unfinished.single())
                    assertEquals(0L, entry.notSent.inWholeBytes, "nothing of ours was left to send")
                    val gone = assertIs<UnfinishedWhy.PeerGone>(entry.why)
                    assertIs<End.PeerReset>(gone.end)
                }
                CloseDrains.NotAtAll -> {
                    // The close was over at the FIN, before the reset: the reset is no part of it, and nothing of ours was missing.
                    assertNothingMissing(closing.await(), "the close was over before the reset")
                }
            }
        }

    @Test
    fun aConnectionThatBreaksWhileTheCloseWaitsIsPeerGoneWithTheEndTheBreakGave() =
        rig.run { pairs ->
            val pair = pairs.create()
            val owed = owedToAPeerThatNeverReads(pair)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { pair.client.close(Duration.INFINITE) }
            yield()
            rig.breakTheConnection(pair)
            val report = assertIs<ShutdownReport.Incomplete>(closing.await(), "a connection that broke is never a clean end")
            val gone = assertIs<UnfinishedWhy.PeerGone>(report.unfinished.single().why)
            when (rig.brokenEnds) {
                BrokenEnds.Reset -> assertIs<End.PeerReset>(gone.end)
                BrokenEnds.Lost -> assertIs<End.Lost>(gone.end)
            }
            owed.cancel()
        }

    /**
     * Messages the peer never takes, queued as an app queues them: what the system cannot hold stays owed (queued in the library), and the
     * queueing itself waits at its limit for a reader that does not come.
     */
    private suspend fun kotlinx.coroutines.CoroutineScope.owedToAPeerThatNeverReads(pair: TcpPair): kotlinx.coroutines.Job {
        rig.peerStopsTaking(pair)
        val count = (rig.unreadBytes.inWholeBytes / SMALL.toLong()).toInt()
        val queued = AtomicLong(0L)
        val queueing =
            async(start = CoroutineStart.UNDISPATCHED) {
                for (n in 0 until count) {
                    if (pair.client.queue(n, Blob(SMALL), Deadline.UntilClosed).fold({ false }, { true })) break
                    queued.incrementAndFetch()
                }
            }
        rig.untilTheQueueIsFull(queueing) { queued.load() }
        return queueing
    }

    /** A message of [size] bytes, small enough to be queued (a larger one is written whole, not queued). */
    private class Blob(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            // per-byte: a test payload of a few KiB, written once per message
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    /** What a failed check shows of [report]: its entries, with what each says of the bytes. */
    private fun entriesOf(report: ShutdownReport): String =
        when (report) {
            is ShutdownReport.Incomplete ->
                report.unfinished.joinToString { entry ->
                    when (entry) {
                        is TcpUnfinished -> "why=${entry.why} notSent=${entry.notSent} sentNoAck=${entry.sentNoAck}"
                        else -> entry.toString()
                    }
                }
            else -> report.toString()
        }

    /** Nothing is missing, and the leaf is the one the engine's sight allows: exactly `Confirmed` or exactly `HandedOver(1)`, or either. */
    private fun assertNothingMissing(
        report: ShutdownReport,
        why: String,
    ) {
        when (rig.sees) {
            CloseSees.Arrivals -> assertSame(ShutdownReport.Clean.Confirmed, report, "the engine saw every byte arrive: $why")
            CloseSees.Never -> {
                val handed = assertIs<ShutdownReport.Clean.HandedOver>(report, "nobody saw it arrive: $why; ${entriesOf(report)}")
                assertEquals(1, handed.connections)
            }
            CloseSees.MayNot -> {
                // An engine that reads the kernel's queue (Linux) may find the last bytes sent and not yet acknowledged at the FIN, although the peer reads
                // them a moment later: an entry then says nothing was unsent (notSent 0). Bytes the class itself still holds are never allowed here.
                if (report is ShutdownReport.Incomplete) {
                    for (entry in report.unfinished) {
                        assertEquals(
                            0L,
                            assertIs<TcpUnfinished>(entry).notSent.inWholeBytes,
                            "no unsent bytes for a peer that read everything: $report",
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val SMALL = 8 * 1024
    }

    private fun assertSomethingMissing(entry: TcpUnfinished) {
        val ack = entry.sentNoAck
        val missing = entry.notSent.inWholeBytes > 0L || (ack is Counted.Known && ack.bytes.inWholeBytes > 0L)
        assertTrue(
            missing,
            "the limit passed with bytes owed, and the entry says none is missing: notSent=${entry.notSent}, sentNoAck=$ack",
        )
    }
}
