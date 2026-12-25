@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendResult
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The results a link's passes answer with, one object per count, taken when a pass first brings that much room ([sending], [receiving]) and
 * not when a count first turns up: how many datagrams a pass finds is the network's timing, and what a pass costs is not to depend on it.
 * They say a count and nothing of the link, so all links share them ([SharedCounts]): 64 slots of them are 3 KB.
 */
@OptIn(InternalIoApi::class)
internal class PassResults {
    private var sends = SENDS.latest
    private var receives = RECEIVES.latest

    /** A send pass of [records] records begins. */
    fun sending(records: Int) {
        if (records > sends.room) sends = SENDS.atLeast(records)
    }

    /** A receive pass into [slots] slots begins. */
    fun receiving(slots: Int) {
        if (slots > receives.room) receives = RECEIVES.atLeast(slots)
    }

    fun took(count: Int): SendResult = sends.tooks[count]

    fun got(count: Int): ReceiveResult = receives.gots[count]

    fun backlog(count: Int): ReceiveResult = receives.backlogs[count]

    private class Sends(
        override val room: Int,
    ) : CountTable {
        val tooks = Array<SendResult>(room + 1) { SendResult.Took(it) }
    }

    private class Receives(
        override val room: Int,
    ) : CountTable {
        val gots = Array<ReceiveResult>(room + 1) { ReceiveResult.Got(it) }
        val backlogs = Array<ReceiveResult>(room + 1) { ReceiveResult.Backlog(it) }
    }

    private companion object {
        val SENDS = SharedCounts(::Sends)
        val RECEIVES = SharedCounts(::Receives)
    }
}

/** Immutable: something for every count from 0 to [room]. */
internal interface CountTable {
    val room: Int
}

/**
 * The largest [CountTable] asked for so far, shared by everyone who asks on any thread. A larger one takes its place and a smaller one never
 * does; whoever holds the one before keeps it, as good as it was.
 */
internal class SharedCounts<T : CountTable>(
    private val make: (room: Int) -> T,
) {
    private val largest = AtomicReference(make(0))

    val latest: T get() = largest.load()

    /** A table with room for [count]: the largest there is, or a new one that is then the largest. */
    fun atLeast(count: Int): T {
        var seen = largest.load()
        if (seen.room >= count) return seen
        val made = make(count)
        while (!largest.compareAndSet(seen, made)) {
            seen = largest.load()
            if (seen.room >= count) return seen
        }
        return made
    }
}
