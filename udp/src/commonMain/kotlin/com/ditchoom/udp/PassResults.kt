package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendResult

/**
 * The results a link's passes answer with, one object per count, made when a pass first brings that much room ([sending], [receiving]) and
 * not when a count first turns up: how many datagrams a pass finds is the network's timing, and what a pass costs is not to depend on it.
 */
@OptIn(InternalIoApi::class)
internal class PassResults {
    private var tooks = emptyArray<SendResult>()
    private var gots = emptyArray<ReceiveResult>()
    private var backlogs = emptyArray<ReceiveResult>()

    /** A send pass of [records] records begins. */
    fun sending(records: Int) {
        if (records >= tooks.size) tooks = Array(records + 1) { SendResult.Took(it) }
    }

    /** A receive pass into [slots] slots begins. */
    fun receiving(slots: Int) {
        if (slots < gots.size) return
        gots = Array(slots + 1) { ReceiveResult.Got(it) }
        backlogs = Array(slots + 1) { ReceiveResult.Backlog(it) }
    }

    fun took(count: Int): SendResult = tooks[count]

    fun got(count: Int): ReceiveResult = gots[count]

    fun backlog(count: Int): ReceiveResult = backlogs[count]
}
