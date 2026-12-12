package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** Why a [Poller.await] returned. */
@InternalIoApi
enum class WakeCause { Readable, Writable, Woken, Deadline }

/** Whether the loop waits for a socket to take more output: only while the network refused a send. */
@InternalIoApi
enum class WriteInterest { None, Wanted }
