package com.ditchoom.testsuite.harness

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.time.Duration

/**
 * The next chunk the peer sent, as text, for the harness's ASCII protocols. A read that cannot answer throws the
 * `TransportFailure.Closed` a peer finish or reset is, so a loop ends the way it did on the owned read.
 */
suspend fun TcpConnection.readText(deadline: Duration): String =
    read(Deadline.Within(deadline)) { readString() }.orReturn { why ->
        throw when (why) {
            End.PeerFinished -> TransportException(TransportFailure.Closed.EndOfStream)
            is End.PeerReset -> TransportException(TransportFailure.Closed.ConnectionReset())
            else -> TransportException(ClosedFault.Answered(why))
        }
    }
