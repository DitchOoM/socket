package com.ditchoom.transport.loop

/** State touched only by its loop thread. */
internal annotation class LoopOnly

/** A lock-free multi-producer hand-off. */
internal annotation class Queue

/** An intrusive link written only by the queue that owns the item. */
internal annotation class Link
