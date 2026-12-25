package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/**
 * One turn of a thread that lives as long as its loop: what the platform puts aside for the thread's end while [turn] runs goes when [turn]
 * does. On Apple that is an autorelease pool, where every Objective-C object a call returns or takes lands, the holder of a Kotlin object
 * and the block of a Kotlin lambda among them; a system thread's own pool is drained when the thread ends, which a loop's never does. The
 * other platforms put nothing aside, and this is [turn] and nothing else.
 *
 * A thread that waits does so outside of a turn, or at its start: what the turn before it left is gone while it waits.
 */
@InternalIoApi
expect inline fun <R> withinTurn(turn: () -> R): R
