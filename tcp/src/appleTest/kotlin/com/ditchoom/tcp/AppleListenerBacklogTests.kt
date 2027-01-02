package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A backlog bounds the connections that wait for their accept, on Network.framework too, whose own "new connection limit" counts down
 * over the listener's whole life.
 */
class AppleListenerBacklogTests {
    private val three =
        when (val made = Backlog.AtMost.of(3)) {
            is Backlog.AtMost.Made.Ok -> made.backlog
            is Backlog.AtMost.Made.BelowOne -> fail("$made")
        }

    @Test
    fun aListenerWithABacklogServesMoreClientsThanItsBacklogOneAfterTheOther() =
        listening { server, accepted ->
            val taken = Channel<TcpEngine>(Channel.UNLIMITED)
            launch { accepted.collect { taken.send(it) } }
            repeat(3 * 3) {
                val client = dial(server)
                taken.receive().close()
                client.abort()
            }
        }

    @Test
    fun aClientPastTheBacklogIsClosedAndTheOnesBeforeItAreServed() =
        listening { server, accepted ->
            // Nobody accepts yet: three wait, and each of the others is told.
            val clients = List(5) { dial(server) }
            val ended = Channel<Unit>(Channel.UNLIMITED)
            val reads =
                clients.map { client ->
                    launch {
                        val failure = assertIs<TransportException>(runCatching { client.readBuffer(60.seconds) }.exceptionOrNull())
                        assertIs<TransportFailure.Closed>(failure.failure)
                        ended.send(Unit)
                    }
                }
            repeat(2) { ended.receive() }
            val taken = Channel<TcpEngine>(Channel.UNLIMITED)
            launch { accepted.collect { taken.send(it) } }
            repeat(3) { taken.receive().close() }
            reads.forEach { it.join() }
            clients.forEach { it.abort() }
        }

    private fun listening(block: suspend CoroutineScope.(PlatformTcpListener, Flow<TcpEngine>) -> Unit) =
        runTestNoTimeSkipping(timeout = 90.seconds) {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bind(BindTo.loopback(LocalPort.Ephemeral), three)
            try {
                block(server, accepted)
            } finally {
                server.close()
            }
        }

    private suspend fun dial(server: PlatformTcpListener): TcpConnection =
        TcpConnection
            .allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            .also { it.open(Dial("127.0.0.1", server.port())) }
            .asTestConnection()
}
