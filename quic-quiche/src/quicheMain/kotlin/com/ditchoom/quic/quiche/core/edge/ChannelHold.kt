@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicSocketDrops
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.udp.LentDrop
import com.ditchoom.quic.quiche.core.udp.LentDrops
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.seconds

/** Whose socket a connection or a listener runs on, and so what its close waits for and its statistics count. */
internal sealed interface ChannelHold {
    data object Owned : ChannelHold

    /** A channel the caller lent, held by [claim]; what its io drops is counted in [drops]. */
    @Published
    class Lent(
        val claim: LentClaim,
        val drops: LentDrops,
    ) : ChannelHold {
        private val told = AtomicReference(HeldTold.No)

        /** Whether this caller is the first to tell that the channel is still held. */
        fun isFirstToTell(): Boolean = told.compareAndSet(HeldTold.No, HeldTold.Yes)
    }
}

/** Whether the observer heard that the lent channel is still held: a close and a wait for the end may both find it. */
private enum class HeldTold { No, Yes }

/** What became of the channel a connection or a listener ran on, once it was closed. */
internal sealed interface LetGo {
    /** Nothing of ours reads it or sends on it. */
    data object Free : LetGo

    /** A thread of ours is still inside the lent channel. It leaves by itself; a connect or serve before that is refused. */
    data object StillHeld : LetGo
}

/**
 * Waits until a lent channel is free again, so a connect or serve right after a close or an end succeeds. A closed io's coroutines end in
 * the close itself where they wait ([LentPump.close]), so what is waited for here is a thread that was inside the channel at that moment. The
 * system decides when that one runs again, so the wait has a bound on [clocks], and a channel that is not free by then is told as such.
 */
internal suspend fun ChannelHold.letGo(clocks: Clocks): LetGo =
    when (this) {
        is ChannelHold.Owned -> LetGo.Free
        is ChannelHold.Lent -> claim.letGo(clocks)
    }

/** [ChannelHold.letGo] of a claim: also what a connect that failed waits for, with the same bound. */
@OptIn(WaitsWithoutBound::class)
internal suspend fun LentClaim.letGo(clocks: Clocks): LetGo =
    when (boundedOn(Until.after(LET_GO_BOUND, clocks)) { awaitReleased() }) {
        is OnClock.Done -> LetGo.Free
        is OnClock.Passed -> LetGo.StillHeld
    }

/** How long a close waits for a thread that is still inside the lent channel. */
private val LET_GO_BOUND = 2.seconds

/** Runs [tell] where [letGo] says that the lent channel is still held and nobody told it before. */
internal inline fun ChannelHold.tellOnce(
    letGo: LetGo,
    tell: () -> Unit,
) {
    if (letGo is LetGo.StillHeld && this is ChannelHold.Lent && isFirstToTell()) tell()
}

/** What a close at [at] left: a thread inside the channel it was lent, which reads nothing more and leaves by itself. */
internal class LentChannelStillHeld(
    override val at: Where.Link,
) : Unfinished {
    override val why: UnfinishedWhy get() = UnfinishedWhy.LimitReached

    override fun describe(out: FactWriter) = out.put("lentChannel", Shown("still held"))

    override fun toString(): String = "LentChannelStillHeld($at)"
}

/** This list with what [letGo] says of the channel that what [at] names was lent. */
internal inline fun List<Unfinished>.plusHeld(
    letGo: LetGo,
    at: () -> Where.Link,
): List<Unfinished> =
    when (letGo) {
        is LetGo.Free -> this
        is LetGo.StillHeld -> this + LentChannelStillHeld(at())
    }

/** These statistics with what a lent channel's io dropped. */
internal fun QuicStatsRead.withSocketDrops(hold: ChannelHold): QuicStatsRead =
    when (hold) {
        is ChannelHold.Owned -> this
        is ChannelHold.Lent ->
            when (this) {
                is QuicStatsRead.Read -> QuicStatsRead.Read(stats.withLent(hold.drops))
                is QuicStatsRead.Ended -> this
            }
    }

private fun QuicConnectionStats.withLent(drops: LentDrops) =
    QuicConnectionStats(
        packetsSent = packetsSent,
        packetsReceived = packetsReceived,
        packetsLost = packetsLost,
        packetsSpuriouslyLost = packetsSpuriouslyLost,
        packetsRetransmitted = packetsRetransmitted,
        bytesSent = bytesSent,
        bytesReceived = bytesReceived,
        bytesAcked = bytesAcked,
        bytesLost = bytesLost,
        streamBytesRetransmitted = streamBytesRetransmitted,
        datagramsSent = datagramsSent,
        datagramsReceived = datagramsReceived,
        paths = paths,
        datagramDrops = datagramDrops,
        socketDrops =
            QuicSocketDrops.LentChannel(
                foreignSource = drops.count(LentDrop.Foreign),
                arrivalsFull = drops.count(LentDrop.ArrivalsFull),
                tooLarge = drops.count(LentDrop.TooLarge),
                unaddressed = drops.count(LentDrop.Unaddressed),
                sendTooLarge = drops.count(LentDrop.SendTooLarge),
                sendUnreachable = drops.count(LentDrop.SendUnreachable),
                sendWouldBlock = drops.count(LentDrop.SendWouldBlock),
                sendRefused = drops.count(LentDrop.SendRefused),
            ),
    )
