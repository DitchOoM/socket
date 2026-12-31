package com.ditchoom.tcp.edge

import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.net.NetworkEdge
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue.Does
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test

/** What a client's dial through this library had come to when nothing more happened to it. */
internal enum class Dialled {
    Connected,
    Reset,
    Refused,
    Waiting,
    ;

    companion object {
        fun of(outcome: Outcome<TcpConnection, Failure>): Dialled =
            outcome.fold({ Connected }) { failure ->
                when (val why = (failure as? NotOpened)?.why) {
                    is TransportFailure.Closed.ConnectionReset -> Reset
                    is TransportFailure.Connect.Refused -> Refused
                    else -> throw AssertionError("a dial came to $failure ($why)")
                }
            }
    }
}

/** What a dial past the queue comes to, once it is told. */
internal fun Does.pastTheQueue(): Dialled =
    when (this) {
        is Does.Waits -> Dialled.Waiting
        is Does.Resets -> Dialled.Reset
        is Does.Refuses -> Dialled.Refused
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
 * Each [NetworkEdge]'s row: the network asked does what the catalogue says of its system. Run against a `FakeNetwork` it is the proof that a test
 * there meets the edge, by exact counts; run against the system itself it is the probe, which claims no more than a system promises.
 */
internal abstract class NetworkEdgeContract {
    /** Runs [ask] on the network under test, which ends with it. */
    abstract fun asking(ask: suspend (AskedNetwork) -> Unit): TestResult

    @Test
    fun clientsPastTheAcceptQueue() = asking { it.answers(ClientsPastTheAcceptQueue) }

    /**
     * What [dialled] must be of a queue of [queue], on a system that [does] this to the clients past it. How many of a burst connect is exact in a
     * fake; a real kernel promises no number.
     */
    protected abstract fun crowded(
        does: Does,
        queue: Int,
        dialled: List<Dialled>,
        said: String,
    )

    /** Exhaustive, so an edge without a row does not compile. */
    private suspend fun AskedNetwork.answers(edge: NetworkEdge<*>) =
        when (edge) {
            ClientsPastTheAcceptQueue -> clientsPastTheAcceptQueue(ClientsPastTheAcceptQueue.on(system).does)
        }

    private suspend fun AskedNetwork.clientsPastTheAcceptQueue(does: Does) {
        val dialled = crowd(QUEUE, CLIENTS)
        crowded(does, QUEUE, dialled, "$system: ${dialled.groupingBy { it }.eachCount()} at a queue of $QUEUE")
    }

    private companion object {
        const val QUEUE = 8
        const val CLIENTS = 32
    }
}
