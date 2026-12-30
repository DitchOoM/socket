package com.ditchoom.testsuite.quic

import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.trust.QuicCertificateCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        QuicClientOptions.Default
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withTraceRing("passive-migration")

    @Test
    fun streamSurvivesPassiveSourceRebind() =
        // Generous whole-test budget: connect + echo + a NAT rebind + a post-rebind echo. A passive rebind drops
        // in-flight packets, so the "after" round-trip can need a PTO-driven retransmit and path validation.
        runQuicTest(timeout = 40.seconds) {
            wrapTestBody {
                withListener(testTlsConfig(), testQuicOptions) { listener ->
                    val serving = launch { listener.serve { acceptEachStream(::echoStream) } }
                    val proxy = createRebindingProxy(listener.port.number)
                    try {
                        // The client runs inline, so a per-step bound fails the test with its own cause and phase.
                        withConnection("127.0.0.1", proxy.proxyPort, testQuicOptions, timeout = 10.seconds) { connection ->
                            connection
                                .openStream {
                                    assertIs<StreamWrite.Written>(send.writeText("before"))
                                    assertEquals("before", receive.readExactly("before".length, BOUNDED_READ))

                                    // Passive rebind: the proxy's source toward the server changes, and the client does
                                    // nothing. The server must keep the stream alive. The swap waits for the proxy's own thread, and
                                    // this block runs on the connection's loop thread: a worker waits for it.
                                    withContext(Dispatchers.Default) { proxy.rebind() }

                                    // The post-rebind round trip absorbs migration recovery (retransmit + path
                                    // validation), bounded well under the 10 s idle timeout so "never recovers" fails.
                                    assertIs<StreamWrite.Written>(send.writeText("after"))
                                    assertEquals(
                                        "after",
                                        receive.readExactly("after".length, Deadline.Within(9.seconds)),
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
