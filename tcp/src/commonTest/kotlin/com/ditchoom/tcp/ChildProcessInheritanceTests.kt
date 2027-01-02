@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Edge case F4 (os-edge-case-catalogue 14): a program the process starts holds every descriptor that is not close-on-exec, so a
 * socket we close stays open, with its port taken and its peer waiting, until that program ends. Each test opens its sockets,
 * starts [IdleChild], then closes ours: what the peer hears, or what the port allows, must not wait for the child. The tests
 * start the program after the sockets exist, as an app that starts a helper while it serves does.
 */
class ChildProcessInheritanceTests {
    private fun tcp() = tcpAvailable()

    @Test
    fun aClientsAbortReachesItsPeerAsAResetWhileAProgramWeStartedLives() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            try {
                val peerEnd = CompletableDeferred<End>()
                val serving = launch { server.serve { peerEnd.complete(readEach { }) } }
                try {
                    val client =
                        TcpConnection
                            .connect(
                                Dial(LOOPBACK, server.port.number),
                                ClientTls.Plaintext,
                            ).orReturn { fail("no connection: $it") }
                    val child = startedOrSkip() ?: return@runTestNoTimeSkipping client.closeInBackground()
                    try {
                        // An abort is the reset a last close sends; a copy of the descriptor in the program keeps it from going out.
                        client.abort()
                        val end = withTimeout(WAIT) { peerEnd.await() }
                        assertTrue(end is End.PeerReset, "the peer did not hear our abort as a reset: $end")
                    } finally {
                        child.stop()
                    }
                } finally {
                    serving.cancel()
                }
            } finally {
                server.stopAccepting()
            }
        }

    @Test
    fun anAcceptedConnectionsAbortReachesItsClientAsAResetWhileAProgramWeStartedLives() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            try {
                val accepted = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val serving =
                    launch {
                        server.serve {
                            accepted.complete(Unit)
                            release.await()
                            abort()
                        }
                    }
                try {
                    val client =
                        TcpConnection
                            .connect(
                                Dial(LOOPBACK, server.port.number),
                                ClientTls.Plaintext,
                            ).orReturn { fail("no connection: $it") }
                    try {
                        withTimeout(WAIT) { accepted.await() }
                        val child = startedOrSkip() ?: return@runTestNoTimeSkipping
                        try {
                            release.complete(Unit) // the handler aborts its end
                            val end = withTimeout(WAIT) { client.readEach { } }
                            assertTrue(end is End.PeerReset, "the client did not hear the abort as a reset: $end")
                        } finally {
                            child.stop()
                        }
                    } finally {
                        client.closeInBackground()
                    }
                } finally {
                    serving.cancel()
                }
            } finally {
                server.stopAccepting()
            }
        }

    @Test
    fun aStoppedListenersPortIsFreeAgainWhileAProgramWeStartedLives() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val first = TcpListener.bindLoopbackWhereNoSystemHandsOut()
            val port = first.port.number
            // Started after the bind and before the stop: it holds the listening socket if that socket is inheritable.
            val child =
                startedOrSkip() ?: run {
                    first.stopAccepting()
                    return@runTestNoTimeSkipping
                }
            try {
                first.stopAccepting()
                assertNothingListensOn(port)
            } finally {
                child.stop()
            }
        }

    /** What another process holds is no reason to fail: the tests here take the next port then. */
    @Test
    fun aPortSomebodyHoldsIsPassedOver() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val holder = TcpListener.bindLoopbackWhereNoSystemHandsOut()
            try {
                assertNull(TcpListener.bindLoopbackUnlessHeld(holder.port.number))
            } finally {
                holder.stopAccepting()
            }
        }

    /** The same without a program: what the case above must not be blamed on. */
    @Test
    fun aStoppedListenersPortIsFreeAgainWithNoProgramStarted() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val first = TcpListener.bindLoopbackWhereNoSystemHandsOut()
            val port = first.port.number
            first.stopAccepting()
            assertNothingListensOn(port)
        }

    /**
     * A dial of [port] does not reach a listener: no socket listens on it, ours or one a program we started kept. The port is not
     * bound again: a bind of a number the system has freed fails when anybody else (another process's outgoing connection, say) was
     * handed it meanwhile, and a dial does not. A dial can also be answered by itself: the system hands the dial a local port that is
     * the dialled one and the two ends are the one socket (a simultaneous open). That is no listener; the failure's text names both ports
     * so that a connection to another process's listener (different ports) is told from it.
     */
    private suspend fun assertNothingListensOn(port: Int) {
        val answered = TcpConnection.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).fold({ it }, { null }) ?: return
        val local = answered.ends.local
        val peer = answered.ends.remote
        answered.closeInBackground()
        if (!aListenerAnswered(local, peer)) return
        fail("something still listens on port $port after stopAccepting: the dial was answered, local port $local, peer port $peer")
    }

    /** The started program, or null after recording that this host starts none. */
    private fun startedOrSkip(): IdleChild? {
        val child = startIdleChild()
        if (child == null) {
            recordSkip(
                ChildProcessInheritanceTests::class,
                SkipReason.TransportUnavailable("this host starts no program"),
                gate = SkipGate.HostCannotProvideIt("starting a program"),
            )
        }
        return child
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
    }
}

/** Whether a connection with these two ends was answered by a listener: not when it is its own peer (a simultaneous open to itself). */
internal fun aListenerAnswered(
    local: ConnectionPort,
    peer: ConnectionPort,
): Boolean = !(local is ConnectionPort.Known && peer is ConnectionPort.Known && local.port.number == peer.port.number)

class SelfConnectIsNoListenerTests {
    @Test
    fun aConnectionWhoseLocalPortIsItsPeerPortIsNoListener() {
        val at = ConnectionPort.Known(com.ditchoom.address.Port(53732))
        assertTrue(!aListenerAnswered(at, at), "a connection to itself was taken for a listener")
        assertTrue(aListenerAnswered(ConnectionPort.Known(com.ditchoom.address.Port(53733)), at), "another port's answer is a listener")
        assertTrue(aListenerAnswered(ConnectionPort.Unknown, at), "an unknown local port cannot be told from a listener")
    }
}
