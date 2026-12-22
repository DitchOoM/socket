@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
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
    private var lastRefusal: DatagramRefusal.PeerRefusal? = null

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

    /** A datagram for [peer] was refused for [why]: counted, and told, as the first of its kind on this link or as one more. */
    fun peerRefused(
        watch: Watch,
        passes: PassCounter,
        peer: PeerKey,
        why: DatagramRefusal.PeerRefusal,
    ) {
        refused++
        val before = lastRefusal
        lastRefusal = why
        val again = before != null && before::class == why::class
        watch.tell(DatagramLayer, Level.Warning, passes) { PeerRefused(peer, why, again, at) }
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
    }
}
