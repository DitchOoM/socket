package com.ditchoom.socket.quic.core.observe

/** The kind of thread the calling thread is now: what a loop or a caller serving a connection in place marked it. */
internal expect fun threadRole(): OpThread

/** Marks the calling thread as [role] until it is marked again. Allocates only on a thread's first mark. */
internal expect fun markThread(role: OpThread)
