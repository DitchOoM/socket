@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What a [DatagramHost] keeps of one hosted link to tell the observer about it: its totals, and the state it last saw (send
 * wait, batching, route epoch) so a change is told once. Plain numbers, set in the host's own turn; nothing here allocates unless a
 * fact is made, and a host with no observer never calls the counting verbs.
 */
@InternalIoApi
internal class HostedWatch(
    val at: com.ditchoom.sansio.Where.Link,
    link: DatagramLink,
) {
    private var datagramsIn = 0L
    private var datagramsOut = 0L
    private var bytesIn = 0L
    private var bytesOut = 0L
    private var refused = 0L
    private var truncated = 0L
    private var firstTurn = UNSET
    private var lastTurn = 0L
    private var epoch = link.pathEpoch
    private var capability = link.capability
    private var wait = SendWait.Open
    private var blockedSince = 0L
    private var retries = 0L
    private var run: Refusals = Refusals.None
    private var longestTold = Duration.ZERO

    /** The run of equal refusals this link is in. */
    private sealed interface Refusals {
        data object None : Refusals

        class Of(
            val peer: PeerKey,
            val why: DatagramRefusal.PeerRefusal,
        ) : Refusals {
            var count = 1L
        }
    }

    /** The interfaces that dropped the last datagram they were given, and how many in a row: the first [runs] places. */
    private var full = Array(FEW) { Via.Unknown }
    private var dropped = LongArray(FEW)
    private var runs = 0

    fun turned(now: Long) {
        if (firstTurn == UNSET) firstTurn = now
        lastTurn = now
    }

    fun received(
        count: Int,
        bytes: Long,
    ) {
        datagramsIn += count
        bytesIn += bytes
    }

    fun sent(
        count: Int,
        bytes: Long,
    ) {
        datagramsOut += count
        bytesOut += bytes
    }

    fun cutBy(count: Long) {
        truncated += count
    }

    /** Totals as they stand now. */
    fun totals(): DatagramTotals = DatagramTotals(datagramsIn, datagramsOut, bytesIn.bytes, bytesOut.bytes, refused, truncated)

    fun lifetime() = if (firstTurn == UNSET) 0.nanoseconds else (lastTurn - firstTurn).nanoseconds

    /** A datagram for [peer] was refused for [why]: counted, and told when it is not as the one before it was. */
    fun peerRefused(
        watch: Watch,
        passes: PassCounter,
        peer: PeerKey,
        why: DatagramRefusal.PeerRefusal,
    ) {
        refused++
        val now = run
        if (now is Refusals.Of && now.why == why) {
            now.count++
            return
        }
        refusalsOver(watch, passes)
        run = Refusals.Of(peer, why)
        watch.tell(DatagramLayer, Level.Warning, passes) { PeerRefused(peer, why, RefusalRun.Began, at) }
    }

    /** Reading the link failed, and the pause is [pause] now: told when it has grown. */
    fun readsPaused(
        watch: Watch,
        passes: PassCounter,
        why: DatagramRefusal.NotNow,
        pause: Duration,
        failures: Int,
    ) {
        if (failures > 1 && pause == longestTold) return
        longestTold = pause
        watch.tell(DatagramLayer, Level.Warning, passes) { ReadsPaused(why, pause, failures, at) }
    }

    /** A datagram of [peer] arrived: if the run of refusals began with it, it is over. */
    fun heard(
        watch: Watch,
        passes: PassCounter,
        peer: PeerKey,
    ) {
        val now = run
        if (now is Refusals.Of && now.peer == peer) refusalsOver(watch, passes)
    }

    /** The refusals changed, their peer was heard, or the link ends. */
    fun refusalsOver(
        watch: Watch,
        passes: PassCounter,
    ) {
        val over = run
        if (over !is Refusals.Of) return
        run = Refusals.None
        watch.tell(DatagramLayer, Level.Info, passes) { PeerRefused(over.peer, over.why, RefusalRun.Ended(over.count), at) }
    }

    /** [via] had no buffer for a datagram to a group. */
    fun groupDropped(
        watch: Watch,
        passes: PassCounter,
        via: Via,
    ) {
        for (i in 0 until runs) {
            if (full[i] != via) continue
            dropped[i]++
            return
        }
        if (runs == dropped.size) {
            full = Array(runs * 2) { if (it < runs) full[it] else Via.Unknown }
            dropped = dropped.copyOf(runs * 2)
        }
        full[runs] = via
        dropped[runs++] = 1L
        watch.tell(DatagramLayer, Level.Info, passes) { GroupDatagramsDropped(via, GroupDrops.Began, at) }
    }

    /** [via] took a datagram: a run of drops there is over. */
    fun took(
        watch: Watch,
        passes: PassCounter,
        via: Via,
    ) {
        for (i in 0 until runs) if (full[i] == via) return runOver(watch, passes, i)
    }

    /** The link ends, and with it every run. */
    fun linkEnds(
        watch: Watch,
        passes: PassCounter,
    ) {
        while (runs > 0) runOver(watch, passes, 0)
    }

    private fun runOver(
        watch: Watch,
        passes: PassCounter,
        place: Int,
    ) {
        val via = full[place]
        val count = dropped[place]
        runs--
        full[place] = full[runs]
        dropped[place] = dropped[runs]
        watch.tell(DatagramLayer, Level.Info, passes) { GroupDatagramsDropped(via, GroupDrops.Ended(count), at) }
    }

    /** Looks at what the link says of itself once per turn and tells what changed since the last look. */
    fun looked(
        watch: Watch,
        passes: PassCounter,
        link: DatagramLink,
        now: Long,
    ) {
        val newEpoch = link.pathEpoch
        if (newEpoch != epoch) {
            epoch = newEpoch
            watch.tell(DatagramLayer, Level.Info, passes) { PathEpochChanged(newEpoch, at) }
        }
        val now2 = link.capability
        if (now2 !== capability) {
            val lower = rank(now2.send) < rank(capability.send) || rank(now2.receive) < rank(capability.receive)
            capability = now2
            if (lower) watch.tell(DatagramLayer, Level.Warning, passes) { BatchingSteppedDown(now2.send, now2.receive, at) }
        }
        val waiting = link.sendWait
        if (waiting == SendWait.QueueFull && wait == SendWait.QueueFull) retries++
        if (waiting != wait) {
            val was = wait
            if (was != SendWait.Open) {
                val since = blockedSince
                val tries = retries
                watch.tell(DatagramLayer, Level.Info, passes) { SendUnblocked(was, (now - since).nanoseconds, tries, at) }
            }
            wait = waiting
            if (waiting != SendWait.Open) {
                blockedSince = now
                retries = 0L
                watch.tell(DatagramLayer, Level.Warning, passes) { SendBlocked(waiting, at) }
            }
        }
    }

    private fun rank(send: SendBatching): Int =
        when (send) {
            SendBatching.OneByOne -> 0
            is SendBatching.Multi -> 1
            is SendBatching.Segmented -> 2
        }

    private fun rank(receive: ReceiveBatching): Int =
        when (receive) {
            ReceiveBatching.OneByOne -> 0
            is ReceiveBatching.Multi -> 1
            is ReceiveBatching.Coalesced -> 2
        }

    private companion object {
        const val UNSET = Long.MIN_VALUE
        const val FEW = 2
    }
}
