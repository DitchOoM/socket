package com.ditchoom.tcp.edge

import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.net.NetworkEdge
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue.Does
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a client's dial through this library had come to when nothing more happened to it. */
internal enum class Dialled {
    Connected,
    Reset,
    Refused,
    Waiting,
    ;

    companion object {
        fun of(outcome: Outcome<TcpConnection>): Dialled =
            outcome.fold({ Connected }) { failure ->
                when (val why = (failure as? Unreachable)?.why) {
                    is TransportFailure.Closed.ConnectionReset -> Reset
                    is TransportFailure.Connect.Refused -> Refused
                    else -> throw AssertionError("a dial came to $failure ($why)")
                }
            }
    }
}

/** A network that a [NetworkEdgeContract] asks: a real system's, or the fake that stands for one. */
internal interface AskedNetwork {
    val system: HostSystem

    /** What [clients] dials at once come to at a listener that asked for a queue of [queue] and accepts nobody. */
    suspend fun crowd(
        queue: Int,
        clients: Int,
    ): List<Dialled>
}

/**
 * Each [NetworkEdge]'s row: the network asked does what the catalogue says of its system. Run against the system itself it is the probe, against a
 * `FakeNetwork` it is the proof that a test there meets the same.
 */
internal abstract class NetworkEdgeContract {
    /** Runs [ask] on the network under test, which ends with it. */
    abstract fun asking(ask: suspend (AskedNetwork) -> Unit): TestResult

    @Test
    fun clientsPastTheAcceptQueue() = asking { it.answers(ClientsPastTheAcceptQueue) }

    /** Exhaustive, so an edge without a row does not compile. */
    private suspend fun AskedNetwork.answers(edge: NetworkEdge<*>) =
        when (edge) {
            ClientsPastTheAcceptQueue -> clientsPastTheAcceptQueue(ClientsPastTheAcceptQueue.on(system).does)
        }

    private suspend fun AskedNetwork.clientsPastTheAcceptQueue(does: Does) {
        val dialled = crowd(QUEUE, CLIENTS).groupingBy { it }.eachCount()

        fun count(what: Dialled) = dialled[what] ?: 0
        val said = "$system: $dialled at a queue of $QUEUE"
        assertTrue(count(Dialled.Connected) in QUEUE until CLIENTS, said)
        val rest = CLIENTS - count(Dialled.Connected)
        when (does) {
            is Does.Waits -> assertEquals(rest, count(Dialled.Waiting), said)
            is Does.Resets -> assertEquals(rest, count(Dialled.Reset), said)
            is Does.Refuses -> assertEquals(rest, count(Dialled.Refused), said)
        }
    }

    private companion object {
        const val QUEUE = 8
        const val CLIENTS = 32
    }
}
