package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed

/**
 * Memory for what a result holds after its call has returned (the head of a failed HTTP call, the bytes of an unreadable
 * message): the application may keep it for as long as it likes and nobody frees it, so it is garbage-collected memory, never a
 * buffer of the connection's own factory (which a pool takes back). Public only so socket's other modules reach it.
 */
@InternalIoApi
fun keptMemory(): BufferFactory = BufferFactory.managed()
