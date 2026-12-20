package com.ditchoom.tcp.testkit.contract

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.fail

/**
 * Connected [TcpPair]s over IPv4 loopback, made by this platform's default TCP engine through the library's own public verbs: the
 * factory a suite is run with when the engine under test is the default one (and the reference a third-party engine's own factory
 * is compared with). Each call binds a fresh listener on a system-picked port, dials it and takes the accepted connection.
 * Call [dispose] when the test is over: it resets what the factory made and stops its listeners; the factory is then reusable.
 */
class LoopbackTcpPairs :
    ContractFactory<TcpPair>,
    RecordedTcpPairs {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val serving = ArrayList<Job>()
    private val made = ArrayList<TcpConnection>()
    private val listeners = ArrayList<TcpListener>()

    // Made on real time: a contract runs under `runTest`, whose virtual clock runs a dial's connect timeout out while the
    // platform's callback is still on its way.
    override suspend fun create(): TcpPair = withContext(Dispatchers.Default) { open { TcpConnection.connect(it) } }

    /** A pair whose client end was dialled through [network]: what a recording of the engine's connection holds. */
    override suspend fun create(network: RecordingNetwork): TcpPair = withContext(Dispatchers.Default) { open { network.connect(it) } }

    private suspend fun open(dial: suspend (Dial) -> Outcome<TcpConnection>): TcpPair {
        val listener =
            TcpListener.bind(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral)).orReturn { fail("not bound: $it") }
        listeners += listener
        val arrivals = Channel<TcpConnection>(Channel.UNLIMITED)
        // A connection closes when its handler returns: each is held until the test is over (the serving job is cancelled).
        serving +=
            scope.launch {
                listener.serve {
                    arrivals.send(this)
                    awaitCancellation()
                }
            }
        val client = dial(Dial(LOOPBACK, listener.port)).orReturn { fail("not connected: $it") }
        made += client
        return TcpPair(client, arrivals.receive())
    }

    /** Resets every connection this factory dialled and stops its servers: the test is over. */
    override fun dispose() {
        for (c in made) c.abort()
        made.clear()
        for (j in serving) j.cancel()
        serving.clear()
        // stopAccepting suspends; a cancelled serving loop has nothing left to wait for it.
        for (l in listeners) scope.launch { l.stopAccepting() }
        listeners.clear()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
