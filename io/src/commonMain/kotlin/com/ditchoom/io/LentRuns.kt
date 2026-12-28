@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Session

/** The wake of a lane that has memory of others, lent by reference: what the pump gives the session it opens. */
@InternalIoApi
interface LentRuns : LaneWake {
    /**
     * Any thread: the owner of [lent] wants it back. What the link still owes of it goes out from a copy, and its segments are closed, which
     * does not wait for the peer ([ByteLink.letGo] says where it does).
     */
    fun letGo(lent: ReadBuffer)
}

/** [LentRuns.letGo] of the pump this session is on; nothing for a session on none, which has linked nothing. */
@InternalIoApi
fun Session.letGo(lent: ReadBuffer) {
    val pump = pumpWake
    if (pump is LentRuns) pump.letGo(lent)
}
