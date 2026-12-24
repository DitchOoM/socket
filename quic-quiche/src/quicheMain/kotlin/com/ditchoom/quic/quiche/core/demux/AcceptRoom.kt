package com.ditchoom.quic.quiche.core.demux

/** Whether the line of connections that wait for an accept has a place for one more. */
internal enum class LineRoom { Free, Full }

/** Asked at each Initial that would start a connection, before anything is kept for it. Loop thread. */
internal fun interface AcceptRoom {
    fun now(): LineRoom
}
