package com.ditchoom.tcp.testkit.contract

import com.ditchoom.io.testkit.contract.BidiPair
import com.ditchoom.io.testkit.contract.PairClose
import com.ditchoom.tcp.TcpConnection
import kotlin.time.Duration

/**
 * Two ends of one TCP connection, made by the engine under test: [client] is the end that dialled, [accepted] the end the server
 * side got. What one writes the other reads. An engine hands its suites a `ContractFactory<TcpPair>` (one fresh pair per call);
 * the factory closes what it made when the test is over.
 */
class TcpPair(
    val client: TcpConnection,
    val accepted: TcpConnection,
) {
    /** The same two ends as the io [BidiPair] the generic stream contracts take: [client] is `left`, [accepted] is `right`. */
    fun bidi(): BidiPair = BidiPair(client, accepted, PairClose({ client.close(Duration.INFINITE) }, { client.abort() }))
}
