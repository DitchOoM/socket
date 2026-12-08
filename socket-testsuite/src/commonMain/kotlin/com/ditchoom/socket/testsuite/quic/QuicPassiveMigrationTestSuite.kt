package com.ditchoom.socket.testsuite.quic

import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.StreamWrite
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Shared **passive** connection-migration test suite (RFC 9000 §9.3 NAT rebinding). Each platform extends this with a
 * [testTlsConfig] and a [createRebindingProxy]; the test body is inherited, guaranteeing parity across JVM, Android,
 * Linux and Apple.
 *
 * The client never moves; the path's *source* address changes underneath it, as a NAT rebind would. A userspace
 * [RebindingProxy] sits between client and the in-process server: the client talks to the proxy, the proxy forwards to
 * the server, and mid-stream the proxy swaps its *upstream* (server-facing) socket for one with a fresh source port.
 * From the server's view that is one connection (unchanged DCID) whose source 4-tuple suddenly changed. The stream must
 * still round-trip afterwards, exercising the server's per-source receive info and reply addressing.
 *
 * ## No escape hatch
 * No hook lets a member return early: on Kotlin/Native there is no `assume`, so an early return is reported as a pass.
 * A platform that genuinely cannot do RFC 9000 §9.3 must override [wrapTestBody] and call `recordSkip(TheMember::class,
 * reason, gate)` without invoking the block, which emits the `[TEST-SKIPPED]` marker the CI skip inventory counts.
 */
abstract class QuicPassiveMigrationTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Platform-specific NAT-rebind proxy (DatagramChannel on JVM, io_uring/POSIX on Linux K/N). */
    abstract fun createRebindingProxy(serverPort: Int): RebindingProxy

    /** Platform hook for skip-on-missing-native-lib semantics; native targets inherit the pass-through. */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    private val testQuicOptions =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            verifyPeer = false,
            idleTimeout = IdleTimeout.After(10.seconds),
        ).withTraceRing("passive-migration")

    @Test
    fun streamSurvivesPassiveSourceRebind() =
        // Generous whole-test budget: connect + echo + a NAT rebind + a post-rebind echo. A passive rebind drops
        // in-flight packets, so the "after" round-trip can need a PTO-driven retransmit and path validation.
        runQuicTest(timeout = 40.seconds) {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving = launch { listener.handleConnections { it.handleStreams(::echoStream) } }
                    val proxy = createRebindingProxy(listener.port)
                    try {
                        // The client runs inline, so a per-step bound fails the test with its own cause and phase.
                        withConnection("127.0.0.1", proxy.proxyPort, testQuicOptions, timeout = 10.seconds) { connection ->
                            connection
                                .openStream { (send, receive) ->
                                    assertIs<StreamWrite.Written>(send.writeText("before"))
                                    assertEquals("before", receive.readExactly("before".length, BOUNDED_READ))

                                    // Passive rebind: the proxy's source toward the server changes, and the client does
                                    // nothing. The server must keep the stream alive.
                                    proxy.rebind()

                                    // The post-rebind round trip absorbs migration recovery (retransmit + path
                                    // validation), bounded well under the 10 s idle timeout so "never recovers" fails.
                                    assertIs<StreamWrite.Written>(send.writeText("after"))
                                    assertEquals(
                                        "after",
                                        receive.readExactly("after".length, ReadPolicy.Bounded(9.seconds)),
                                        "stream did not round-trip after passive source rebind",
                                    )
                                }.orFail()
                        }
                    } finally {
                        serving.cancel()
                        proxy.close()
                    }
                }
            }
        }
}

/**
 * A userspace UDP forwarder that simulates a NAT rebind. Client ↔ [proxyPort] ↔ server. [rebind] swaps the upstream
 * (server-facing) socket for one with a new source port, so the server sees the same connection arrive from a new
 * 4-tuple. Each platform implements it over its native UDP API.
 */
interface RebindingProxy {
    /** The local port the client connects to (the proxy's client-facing socket). */
    val proxyPort: Int

    /** Swap the upstream socket for a fresh source port — the NAT rebind. */
    fun rebind()

    /** Stop the pump loops and release all sockets/resources. */
    suspend fun close()
}
