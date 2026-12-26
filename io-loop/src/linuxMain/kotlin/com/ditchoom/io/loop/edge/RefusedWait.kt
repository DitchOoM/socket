package com.ditchoom.io.loop.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.EpollFailure
import com.ditchoom.io.loop.SeatStanding
import platform.posix.EBADF

/** Why a wait of this seat ended refused or closed, as the negative errno a system call would have given: the kernel's own refusal to watch, or `-EBADF`. */
@InternalIoApi
fun ReadinessSeat.closedErrno(): Int =
    when (val now = standing) {
        is SeatStanding.Refused ->
            when (val refusal = now.failure) {
                is EpollFailure -> -refusal.errno
                else -> -EBADF
            }
        SeatStanding.Gone, SeatStanding.Seated -> -EBADF
    }
