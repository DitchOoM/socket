package com.ditchoom.transport.loop

/** Why a [Poller.await] returned. */
@InternalSocketLoopApi
enum class WakeCause { Readable, Writable, Woken, Deadline }

/** Whether the loop waits for a socket to take more output: only while the network refused a send. */
@InternalSocketLoopApi
enum class WriteInterest { None, Wanted }
