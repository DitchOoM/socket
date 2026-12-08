package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.CheckClose
import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.conn.Conn
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.conn.Offer
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.session.QuicResumption
import com.ditchoom.socket.quic.verifyServerAfterHandshake

/**
 * A client's check of its server once the handshake completed (see [verifyServerAfterHandshake]): against the chain the
 * handshake copied ([chain]), so a server that already closed is checked as one that has not, on the caller's context,
 * so a verifier never runs on the loop. A passed check lifts the hold on the connection's output.
 */
internal class ServerCheck(
    private val connection: CoreConnection,
    private val conn: Conn,
    private val chain: KeptChain,
) {
    /**
     * What a connect does once its connection started, the server's chain let go whatever happens: the handshake, the
     * server's check, and the [resumption]'s early-data block where [runEarlyData] runs it.
     */
    suspend fun connected(
        resumption: QuicResumption,
        offer: Offer,
        serverName: String,
        options: QuicOptions,
        budget: HandshakeBudget,
    ) {
        try {
            connection.runEarlyData(resumption, offer) {
                connection.established()
                verify(serverName, options, budget)
            }
        } finally {
            letGo()
        }
    }

    /**
     * Refuses a server that fails the check with the alert its failure calls for; lets its held output go otherwise, and
     * its session tickets, which no refused server's are.
     */
    suspend fun verify(
        serverName: String,
        options: QuicOptions,
        budget: HandshakeBudget,
    ) {
        verifyServerAfterHandshake(
            serverName,
            options,
            connection.resumption,
            connection.bufferFactory,
            budget,
            chain::copy,
        ) { close ->
            when (close) {
                is CheckClose.Refused -> endRefused(close.refusal)
                is CheckClose.Overdue -> endOverdue()
                is CheckClose.Abandoned -> connection.closeNow(QuicError.NoError)
            }
        }
        connection.edge.serverPassed()
        conn.submit(ServerChecked(), CallerPlace.HandToLoop)
    }

    /** Ends a client whose check outlasted the handshake's deadline, as a handshake past it, and raises the end it then has. */
    private suspend fun endOverdue(): Nothing {
        conn.submit(ServerCheckOverdue(), CallerPlace.HandToLoop)
        raise(
            Raised.ConnEnded(
                connection.edge.closed
                    .await()
                    .end,
            ),
            QuicCloseCircumstance.HandshakeFailed,
        )
    }

    /**
     * Ends a client whose check refused its server, for [refusal], and raises the refusal once the connection has ended:
     * the check's verdict, even where the server's own close ended the connection first.
     */
    private suspend fun endRefused(refusal: ServerCertificateRefusal): Nothing {
        connection.edge.serverRefused()
        conn.submit(ServerCheckRefused(refusal), CallerPlace.HandToLoop)
        connection.edge.closed.await()
        raise(Raised.ConnEnded(ConnEnd.ServerCertificateRefused(refusal)), QuicCloseCircumstance.HandshakeFailed)
    }

    /** The server's chain is freed, now or when it arrives. */
    fun letGo() = chain.letGo()
}

/** The client's check of its server outlasted the handshake's deadline: the connection ends as a handshake past it. */
internal class ServerCheckOverdue : ConnWork() {
    override fun run(inside: Inside) = inside.serverCheckOverdue()

    override fun gone(end: ConnEnd) = Unit
}

/** The client's check refused its server for [refusal]: the connection ends with it, the server told its TLS alert. */
internal class ServerCheckRefused(
    private val refusal: ServerCertificateRefusal,
) : ConnWork() {
    override fun run(inside: Inside) = inside.serverRefused(refusal)

    override fun gone(end: ConnEnd) = Unit
}

/** The server passed its check: the output held for it leaves. */
private class ServerChecked : ConnWork() {
    override fun run(inside: Inside) = inside.serverChecked()

    override fun gone(end: ConnEnd) = Unit
}
