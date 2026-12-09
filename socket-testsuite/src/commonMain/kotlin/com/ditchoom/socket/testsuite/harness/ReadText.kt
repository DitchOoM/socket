package com.ditchoom.socket.testsuite.harness

import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.read
import kotlin.time.Duration

/**
 * The next chunk the peer sent, as text, for the harness's ASCII protocols. A read that cannot answer throws the
 * [SocketClosedException] a peer finish or reset is, so a loop ends the way it did on the owned read.
 */
suspend fun ClientSocket.readText(deadline: Duration): String =
    read(ReadPolicy.Bounded(deadline)) { it.readString() }.orReturn { why ->
        throw when (why) {
            End.PeerFinished -> SocketClosedException.EndOfStream()
            is End.PeerReset -> SocketClosedException.ConnectionReset("The peer reset the connection.")
            else -> SocketClosedException.General("A read answered $why")
        }
    }
