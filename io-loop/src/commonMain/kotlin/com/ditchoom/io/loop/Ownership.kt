package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi

/** State touched only by the thread that holds the connection's owner word. */
@InternalIoApi
annotation class Confined

/** State touched only by its loop thread. */
@InternalIoApi
annotation class LoopOnly

/** State written by one owner and read by any thread: one atomic holding an immutable value. */
@InternalIoApi
annotation class Published

/** A lock-free multi-producer hand-off. */
@InternalIoApi
annotation class Queue

/** A lock-free free list. */
@InternalIoApi
annotation class Pool

/** State used by one caller coroutine at a time. */
@InternalIoApi
annotation class CallerSide

/** An intrusive link written only by the queue that owns the item. */
@InternalIoApi
annotation class Link

/**
 * A sealed state with one holder: only the file [owner] names (a path under core, such as `loop/Seat.kt`) may declare
 * a mutable holder of it, a `var` or an atomic cell. Anywhere else it is passed as a value, published, or named by a
 * ticket.
 */
@InternalIoApi
@Target(AnnotationTarget.CLASS)
annotation class SingleOwner(
    val owner: String,
)
