package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.core.edge.CoreQuicConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * PROTOTYPE. The coroutine dispatcher of this connection's own loop thread. Code run in `withContext(connection.dispatcher)`
 * runs one step at a time, on the thread that serves the connection while its loop lives, so a read or a send inside it
 * resumes on the thread it suspended on. A step that blocks holds up every connection of that loop. After the connection
 * ended, a step still runs; after the loop stopped it runs on [Dispatchers.Default], still one at a time.
 */
val QuicConnection.dispatcher: CoroutineDispatcher
    get() = (this as? CoreQuicConnection)?.loopDispatcher() ?: Dispatchers.Default
