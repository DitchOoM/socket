@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.resumeOffThisThread
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Any thread: how many bytes of this seat's writes went out to the peer, in all, as its loop finds it now. The write that waits may go on for it
 * ([SeatGathers.sentOut]), and a failure it meets ends the seat.
 */
internal suspend fun TcpSeat.sentOut(): Long =
    suspendCancellableCoroutine { asked ->
        runOnLoop {
            val known =
                try {
                    sentOutNow()
                } catch (e: Exception) {
                    close(e)
                    0L
                }
            asked.resumeOffThisThread(Result.success(known))
        }
    }
