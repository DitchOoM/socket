package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi

/**
 * What the hosts of one loop receive into and write from, when many of them share it: one inbox, because a turn hands every datagram on
 * before the next read, and a few send blocks, each held by a link only while it has datagrams its socket would not take yet. So a host
 * that waits holds no datagram memory at all, and a thousand of them cost what one does.
 *
 * Every size is [slots]' and every block comes from [factory]. One thread uses it, the loop's; [free] it once every host over it is closed:
 * a link may keep a view of a block it was lent until it is closed itself.
 */
@InternalIoApi
@InternalLinkLoopApi
class HostMemory(
    private val factory: BufferFactory,
    val slots: DatagramSlots = DatagramSlots.Standard,
) {
    internal val inbox = DatagramInbox(factory, slots.count, slots.slotBytes, cachedPeers = 1)
    private val spare = ArrayList<SendBlock.Of>()

    /** How many send blocks were ever made: as many as links had datagrams waiting at the same time. */
    var blocksMade: Int = 0
        private set

    internal fun take(): SendBlock.Of {
        if (spare.isNotEmpty()) return spare.removeAt(spare.size - 1)
        blocksMade++
        return SendBlock.Of(factory.allocate((slots.count * slots.slotBytes).bytes))
    }

    internal fun giveBack(block: SendBlock.Of) {
        spare.add(block)
    }

    fun free() {
        inbox.free()
        for (i in spare.indices) spare[i].memory.freeNativeMemory()
        spare.clear()
    }
}

/** The block an outbox writes its datagrams in, while it has one. A shared block is one object for its whole life, so lending it makes none. */
internal sealed interface SendBlock {
    data object None : SendBlock

    class Of(
        val memory: PlatformBuffer,
    ) : SendBlock
}

/** Where the hosts' links are waited on: the loop's poller, told of each link before the host first uses it and before the host closes it. */
@InternalIoApi
@InternalLinkLoopApi
interface LinkSeats {
    /** The host is about to host [link]: whether this loop can wait on it ([DatagramLink.waits]). */
    fun seat(link: DatagramLink): Seated

    /** The host is about to close [link], which it hosted. */
    fun unseat(link: DatagramLink)

    /** Reading [link] failed, and the host reads it again later: until [readAgain], news of it is not waited for, as its poller may report the failure at once each time. */
    fun rest(link: DatagramLink) = Unit

    /** The rest of [link] is over. */
    fun readAgain(link: DatagramLink) = Unit

    /** Nobody is told: whoever drives the host waits on its links itself. */
    @InternalIoApi
    companion object Nobody : LinkSeats {
        override fun seat(link: DatagramLink): Seated = Seated.Yes

        override fun unseat(link: DatagramLink) = Unit
    }
}

/** Whether a loop waits on a link. Closed. */
@InternalIoApi
@InternalLinkLoopApi
enum class Seated { Yes, NotDriven }
