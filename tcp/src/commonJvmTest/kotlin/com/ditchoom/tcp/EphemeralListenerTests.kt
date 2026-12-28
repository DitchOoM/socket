package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.tcp.internal.nio.util.LoopbackReach
import com.ditchoom.tcp.internal.nio.util.bindEphemeralServerChannel
import com.ditchoom.tcp.internal.nio.util.drawReachable
import com.ditchoom.tcp.internal.nio.util.loopbackReach
import com.ditchoom.tcp.nio.SelectorTcpListener
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.ServerSocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * An ephemeral listener is one IPv4 loopback clients reach. On Darwin a dual-stack listener can be handed a
 * port whose IPv4 half another socket holds, and every `127.0.0.1` connection then goes to that socket.
 * The stranger here is a plain loopback listener the candidate's proof is steered at, which is the same
 * observation on every platform.
 */
class EphemeralListenerTests {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun aListenerAConnectionReachesIsReached() =
        runBlocking {
            ServerSocketChannel.open().use { listener ->
                listener.socket().bind(null, 1)
                val dial = InetSocketAddress(loopback, listener.socket().localPort)
                assertEquals(LoopbackReach.Reaches, listener.loopbackReach(dial))
            }
        }

    @Test
    fun aConnectionAStrangerTakesIsIntercepted() =
        runBlocking {
            ServerSocket(0, 1, loopback).use { stranger ->
                ServerSocketChannel.open().use { listener ->
                    listener.socket().bind(null, 1)
                    assertEquals(LoopbackReach.Intercepted, listener.loopbackReach(InetSocketAddress(loopback, stranger.localPort)))
                }
            }
        }

    /** The listener draws again past a stranger. */
    @Test
    fun aPlainNioCandidateAStrangerInterceptsIsClosedAndAnotherDrawn() =
        runBlocking {
            ServerSocket(0, 1, loopback).use { stranger ->
                val candidates = mutableListOf<ServerSocketChannel>()
                val chosen =
                    bindEphemeralServerChannel(
                        backlog = 1,
                        bind = { ServerSocketChannel.open().also { it.socket().bind(null, 1) }.also { candidates += it } },
                        dial = { candidate ->
                            val port = if (candidate === candidates.first()) stranger.localPort else candidate.socket().localPort
                            InetSocketAddress(loopback, port)
                        },
                    )
                try {
                    // The proof of a candidate times out on the real clock (LOOPBACK_PROOF_TIMEOUT), so on a loaded machine a good candidate can be
                    // judged intercepted too and drawn past: the library promises a replacement, not that exactly one was needed.
                    assertTrue(candidates.size >= 2, "the intercepted candidate was replaced by another draw")
                    assertFalse(candidates.first().isOpen, "the intercepted candidate was left open")
                    assertSame(candidates.last(), chosen)
                    assertTrue(chosen.isOpen)
                    assertTrue(chosen.isBlocking, "the proof leaves the channel's blocking mode to the caller")
                } finally {
                    chosen.close()
                }
            }
        }

    /**
     * Every draw intercepted: the fault says how many draws, from what, and which port the last one was and why it was refused. The proof is
     * said, not made: with a real stranger a connect that is slow or refused (a loaded host, no ephemeral port left to dial from) is
     * [LoopbackReach.Unverifiable], which hands the candidate over, and this test went red once for that (the bundle held no verdict to say so).
     */
    @Test
    fun everyCandidateInterceptedEndsWithAFaultThatNamesTheLastRefusal() =
        runBlocking {
            val candidates = mutableListOf<ServerSocketChannel>()
            val thrown =
                assertFailsWith<TransportException> {
                    drawReachable(
                        bind = { ServerSocketChannel.open().also { it.socket().bind(null, 1) }.also { candidates += it } },
                        prove = { LoopbackReach.Intercepted },
                    )
                }
            val fault = assertIs<IoFault.NoEphemeralPort>(thrown.failure)
            assertEquals(candidates.size, fault.attempts)
            assertTrue(candidates.none { it.isOpen }, "an intercepted candidate was left open")
            val last = assertIs<IoFault.PortUnavailable>(fault.last)
            assertEquals(Port(candidates.last().socket().localPort), last.port)
        }

    /** A proof that could not be made proves nothing against the candidate: it is handed over, the first one. */
    @Test
    fun aCandidateWhoseProofCouldNotBeMadeIsHandedOver() =
        runBlocking {
            val candidates = mutableListOf<ServerSocketChannel>()
            val chosen =
                drawReachable(
                    bind = { ServerSocketChannel.open().also { it.socket().bind(null, 1) }.also { candidates += it } },
                    prove = { LoopbackReach.Unverifiable },
                )
            try {
                assertSame(candidates.single(), chosen)
                assertTrue(chosen.isOpen)
            } finally {
                chosen.close()
            }
        }

    @Test
    fun aCallerTimeoutShorterThanAPlainNioProofPropagatesAndLeaksNoCandidate() =
        runBlocking {
            ServerSocket(0, 1, loopback).use { stranger ->
                val candidates = mutableListOf<ServerSocketChannel>()
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(100) {
                        bindEphemeralServerChannel(
                            backlog = 1,
                            bind = { ServerSocketChannel.open().also { it.socket().bind(null, 1) }.also { candidates += it } },
                            dial = { InetSocketAddress(loopback, stranger.localPort) },
                        )
                    }
                }
                assertEquals(1, candidates.size, "a cancelled caller must not cause another draw")
                assertFalse(candidates.single().isOpen, "the candidate leaked")
            }
        }

    @Test
    fun anEphemeralTcpListenerAcceptsAnIpv4LoopbackClient() =
        runBlocking {
            val server = SelectorTcpListener()
            server.bindLoopback()
            try {
                val port = server.port().number
                assertTrue(port > 0)
                val pending = java.net.Socket(loopback, port)
                pending.close()
            } finally {
                server.close()
            }
        }
}
