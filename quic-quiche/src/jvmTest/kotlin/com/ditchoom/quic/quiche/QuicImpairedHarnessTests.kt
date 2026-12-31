package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.harness.NetworkHarnessScope
import com.ditchoom.testsuite.harness.withNetworkHarness
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * **Our client against our server across an impaired path** — the first interop cell in this repository
 * that is neither an in-process pipe nor a clean loopback.
 *
 * `udp-toxi` is transport-agnostic: it moves datagrams, and QUIC is datagrams, so pointing a second
 * named relay at `quic-echo` puts a real handshake and a real stream behind real packet loss (P2
 * `impairedQuic` of RFC_UNIFIED_NETWORK_TEST_HARNESS).
 *
 * ## What these assert, and what they deliberately do not
 * A dropped datagram here is a **lost QUIC packet**, so loss is absorbed by loss recovery and surfaces
 * as latency, not as a failed read. Asserting "the echo came back" is the honest assertion; asserting
 * anything per-datagram would be asserting quiche's recovery schedule, which is not ours and changes
 * between releases.
 *
 * **But a successful echo does not prove anything was dropped**, so every impaired case also asserts
 * the relay's own tally ([NetworkHarnessScope.quicRelayStats]). Without it this suite passes
 * identically against a relay that silently forwarded everything — the shape that makes an impairment
 * matrix green and meaningless, and the one the UDP suite avoids by asserting a specific datagram.
 *
 * ⚠️ **`dropEvery(n)` defaults to `offset = 0`, so the first datagram of each impaired leg is dropped —
 * which is the client's first Initial.** The handshake therefore recovers through one Initial PTO at
 * quiche's 333ms initial RTT (~1s uplink-only, ~2s both legs), and its RTT sample includes that wait.
 *
 * ⚠️ **Which later datagram a count-based schedule hits depends on how many datagrams each side sends,
 * so it moves whenever batching or coalescing changes.** On roughly one run in five, the both-legs
 * schedule drops the client's first stream packet. Its retransmission then waits out a PTO inflated by
 * that handshake sample (srtt ~1s, rttvar ~0.5s) and reaches the server ~4.5s after the handshake. The
 * echo server used to accept streams for 3s only, so it never echoed and the client idled out at 30s
 * (run 129233965669; 4 runs in 60 in-process). [echoConnection] now accepts for the life of the
 * connection, and `EchoConnectionLateStreamTests` pins the late arrival without loss.
 *
 * ## Why JVM-only
 * Same reasoning as `UdpHarnessTests`: the sidecars are reachable from `jvmTest` under the `harnessUp`
 * window, and this needs `:testsuite`'s control plane.
 *
 * **Skip-on-unreachable, never flaky-fail:** every body runs inside [withNetworkHarness], so with the
 * stack down each test is a printed skip rather than a failure. Assertions inside the block are real.
 *
 * ⚠️ These can only fail as of #577. Before it, a wrong answer from a reachable harness was swallowed
 * and reported as a skip.
 */
class QuicImpairedHarnessTests {
    /**
     * ⚠️ **The budget that matters is the connect's and the reads', not the idle timeout.** RFC 9000 §10.1
     * makes the effective idle timeout the *minimum* of the two endpoints', and `QuicEchoTestServer`
     * advertises 30s — so raising the client's above that changes nothing, and idle never fires here
     * anyway because PTO probes keep packets arriving.
     */
    private val quicOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /** One stream round trip — the assertion these tests are actually about. */
    private suspend fun echoOnce(
        connection: QuicConnection,
        payload: String,
    ): String =
        connection
            .openStream {
                val out = connection.bufferFactory.allocate(payload.length.bytes)
                val written =
                    try {
                        out.writeText(payload)
                        out.resetForRead()
                        send.seam.write(out, SendEnd.Finish, Deadline.Within(60.seconds))
                    } finally {
                        out.freeNativeMemory()
                    }
                assertEquals<StreamWrite>(StreamWrite.Written, written, "the impaired stream's request was not sent")
                val text = StringBuilder()
                // Every variant of the end is kept: collapsing them into one would lose which it was, on the failures
                // where the variant is the whole diagnosis.
                val end = receive.seam.readEach { text.append(it.readText(it.remaining())) }
                assertEquals<ScopedRead.NoData>(ScopedRead.End.PeerFinished, end, "the impaired stream ended so after '$text'")
                text.toString()
            }.getOrElse { throw AssertionError("no stream over the relay: $it") }

    /** Run one echo through the relay at [endpointHost]:[endpointPort] and return what came back. */
    private suspend fun echoThroughRelay(
        endpointHost: String,
        endpointPort: Int,
        payload: String,
    ): String =
        connectQuicOnCore(Dial(endpointHost, endpointPort), quicOptions, TransportConfig.Default.leaked(), 60.seconds) {
            echoOnce(it, payload)
        }.getOrElse { throw AssertionError("not connected through the relay: $it") }

    @Test
    fun aCleanRelayRoundTripsAStream() {
        recordedBlocking(Dispatchers.IO) {
            withNetworkHarness {
                // The control: the relay itself must not break QUIC. Without it a red impaired case
                // could be the relay rather than the loss.
                impairedQuic(clientToServer = FaultSchedule.CLEAN) { endpoint ->
                    assertEquals(
                        "through-the-relay",
                        echoThroughRelay(endpoint.host, endpoint.port, "through-the-relay"),
                        "a CLEAN udp-toxi relay broke a QUIC stream, so every impaired assertion beside " +
                            "this one would be measuring the relay rather than the impairment",
                    )
                    val stats = quicRelayStats()
                    assertEquals(
                        0,
                        stats.clientToServer.dropped,
                        "the CLEAN control dropped datagrams ($stats), so a schedule leaked across tests " +
                            "and every 'survives loss' result below is against an unknown impairment",
                    )
                }
            }
        }
    }

    @Test
    fun aStreamSurvivesLossOnTheClientToServerLeg() {
        recordedBlocking(Dispatchers.IO) {
            withNetworkHarness {
                impairedQuic(clientToServer = FaultSchedule { dropEvery(n = 3) }) { endpoint ->
                    assertEquals(
                        "lossy-uplink",
                        echoThroughRelay(endpoint.host, endpoint.port, "lossy-uplink"),
                        "a stream did not survive one-in-three loss on the uplink — QUIC absorbs that " +
                            "through loss recovery, so this is retransmission failing, not a lossy network",
                    )
                    val stats = quicRelayStats()
                    assertTrue(
                        stats.clientToServer.dropped > 0,
                        "the uplink schedule was accepted but nothing was dropped ($stats) — the echo " +
                            "succeeded because the path was clean, so this proved nothing",
                    )
                }
            }
        }
    }

    @Test
    fun aStreamSurvivesLossOnBothLegs() {
        recordedBlocking(Dispatchers.IO) {
            withNetworkHarness {
                impairedQuic(
                    clientToServer = FaultSchedule { dropEvery(n = 4) },
                    serverToClient = FaultSchedule { dropEvery(n = 4) },
                ) { endpoint ->
                    assertEquals(
                        "lossy-both-ways",
                        echoThroughRelay(endpoint.host, endpoint.port, "lossy-both-ways"),
                        "loss on both legs killed the exchange — impairing both exercises recovery the " +
                            "uplink-only case does not",
                    )
                    val stats = quicRelayStats()
                    assertTrue(
                        stats.clientToServer.dropped > 0 && stats.serverToClient.dropped > 0,
                        "one or both legs dropped nothing ($stats) — a two-leg assertion that only " +
                            "impaired one leg is a one-leg test wearing the wrong name",
                    )
                }
            }
        }
    }
}
