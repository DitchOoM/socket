package com.ditchoom.socket.quic

/** The id of the calling thread, for comparing two callers within one turn. */
internal expect fun currentThreadId(): Long
