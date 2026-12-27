package com.ditchoom.webtransport.testkit.contract

import com.ditchoom.io.testkit.contract.BidiConnection
import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.ResettablePair
import com.ditchoom.io.testkit.contract.StoppablePair
import com.ditchoom.io.testkit.contract.UniConnection
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportServerSession
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream

/**
 * The two ends of one established WebTransport session: what [client] opened, [server] accepts, and the other way round. [failServer] makes
 * the block that has the server's end throw, which resets the session with no close.
 */
class WebTransportSessions(
    val client: WebTransportSession,
    val server: WebTransportServerSession,
    val failServer: () -> Unit,
)

/**
 * What an engine gives the WebTransport contracts: sessions over its own transport, and the fixtures the io stream contracts
 * take, made on them. One rig per test case; the engine closes it after the case. A WebTransport stream exists only after its
 * session's CONNECT was answered, so every fixture is made on a session whose handshake is complete.
 *
 * The pairs have their streams made visible to each other first, as a WebTransport peer needs: a stream does not exist at the
 * peer until a byte of it arrives, so a pair primes its stream with one byte its accepting end reads and drops.
 */
interface WebTransportContractRig {
    /** An established session, both ends. */
    suspend fun sessions(): WebTransportSessions

    /** One bidirectional stream, both ends, primed and clean. */
    suspend fun bidiPair(): BidiPair

    /** As [bidiPair], with the reset the carrier gives a stream and its codes. */
    suspend fun resettablePair(): ResettablePair<WebTransportAppErrorCode, WebTransportStream>

    /** As [bidiPair], with the stop the carrier gives a stream and its codes. */
    suspend fun stoppablePair(): StoppablePair<WebTransportAppErrorCode, WebTransportStream>

    /** The bidirectional openers of a session; ending the connection closes the session from the client. */
    suspend fun bidiConnection(): BidiConnection<WebTransportStream>

    /** The unidirectional openers of a session; ending the connection closes the session from the client. */
    suspend fun uniConnection(): UniConnection<WebTransportSendStream, WebTransportReceiveStream>
}
