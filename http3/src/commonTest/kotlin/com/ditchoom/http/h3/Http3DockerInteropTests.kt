package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.io.retainAll
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * **QPACK eviction interop** against an INDEPENDENT HTTP/3 implementation (aioquic / lsqpack) running
 * in a local Docker container (`http3/docker-interop/`, started via `run-server.sh`).
 *
 * Why a third party: the in-process loopback ([Http3LoopbackTestSuite]) round-trips our encoder through
 * *our own* decoder, so a bug symmetric across both halves could hide. A foreign decoder (lsqpack) can't
 * be wrong in the same way — if our encoder's dynamic-table **eviction** accounting drifts from the wire
 * contract (RFC 9204 §2.1.3), lsqpack raises a decompression / decoder-stream error and the connection
 * dies, failing this test. Running on loopback also avoids the UDP/443 egress flakiness that makes
 * [Http3PublicEndpointInteropTests] skip on WSL2/CI.
 *
 * The driver issues many requests on ONE connection, each carrying a distinct large custom header, to
 * push the encoder's dynamic table past capacity so it evicts and then re-references / re-inserts entries
 * — exactly the churn the eviction tune enables. With the default 4096-octet table and ~220-octet
 * entries, the table fills after ~18 entries, so 64 requests force dozens of evictions. The server echoes
 * each `x-*` request header back as `echo-x-*`; the test asserts every echo matches, proving lsqpack
 * decoded our (evicting) encoder stream correctly the whole way through.
 *
 * **Skip-on-unreachable, never flaky-fail.** If the Docker server is not up on 127.0.0.1:4433 the
 * handshake fails before [connected] flips and the test logs a SKIP. A failure *after* the connection is
 * established (a wrong echo, or a QPACK-triggered connection close) re-throws — that is a real regression.
 */
class Http3DockerInteropTests {
    private val host = "127.0.0.1"
    private val port = 4433

    private val quicOptions =
        QuicOptions.Default
            .withPeerVerification(PeerVerification.Skipped)
// the local server uses a self-signed cert; we are testing QPACK, not PKI
            .withIdleTimeout((IdleTimeout.After.of(20.seconds) as IdleTimeout.After.Made.Ok).timeout)
            // A server that is not there never refuses a UDP client: the handshake runs to its bound. The running one
            // answers in milliseconds, so the bound is what a missing server costs.
            .withHandshakePolicy(HandshakePolicy.Bounded(4.seconds))

    // Zero-copy stream I/O reads each buffer's native address ⇒ native-memory factory on K/N.
    private val connectionOptions = TransportConfig.Default.leaked().withBufferFactory(BufferFactory.deterministic())

    @Test
    fun evictingEncoderRoundTripsAgainstAioquic_orSkips() =
        recordedTest(timeout = 90.seconds) {
            withContext(Dispatchers.Default) {
                var connected = false
                try {
                    // `timeout` caps the WHOLE operation (handshake + all 64 round-trips + teardown), so
                    // it must absorb CI/full-suite CPU + single-process-aioquic contention, not just the
                    // handshake — 30s is generous headroom over the ~0.5s isolated run.
                    connectHttp3(Quiche, Origin.Https(host, port), quicOptions, connectionOptions.withConnectTimeout(30.seconds)) {
                        // Let the server SETTINGS (its QPACK_MAX_TABLE_CAPACITY) arrive so our encoder
                        // activates its dynamic table before we start issuing requests.
                        withTimeout(15.seconds) { peerSettings() }
                        connected = true // past the handshake — failures below are real regressions

                        val recurring = QpackHeaderField("x-recurring", "stable-token-kept-across-every-request")
                        val total = 64
                        for (i in 0 until total) {
                            // ~180-octet value ⇒ entry ≈ name+value+32 ≈ 220 octets; the 4096 table holds
                            // ~18 of these, so by request ~18 the encoder must evict to keep inserting.
                            val value = "x".repeat(180) + "-$i"
                            val fields =
                                mutableListOf(
                                    QpackHeaderField("x-evict-$i", value),
                                    recurring, // re-referenced every request: pinned while in-flight, ages toward eviction
                                )
                            // Periodically re-send a header old enough to have been evicted: the encoder
                            // must treat it as brand-new (re-insert), and lsqpack must still decode it.
                            if (i >= 24 && i % 4 == 0) {
                                val old = i - 22
                                fields += QpackHeaderField("x-evict-$old", "x".repeat(180) + "-$old")
                            }

                            val response =
                                request(
                                    Http3Request(
                                        method = Method.Get,
                                        authority = Authority(host),
                                        path = RequestTarget("/item-$i"),
                                        headers = fields,
                                    ),
                                )
                            try {
                                assertEquals(200, response.status, "request $i status")
                                assertEquals(
                                    value,
                                    response.headers.firstOrNull { it.name == "echo-x-evict-$i" }?.value,
                                    "request $i: server (lsqpack) must decode our evicting encoder's x-evict-$i",
                                )
                                assertEquals(
                                    recurring.value,
                                    response.headers.firstOrNull { it.name == "echo-x-recurring" }?.value,
                                    "request $i: x-recurring must survive table churn",
                                )
                                response.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                                    .freeIfNeeded()
                            } finally {
                                response.close()
                            }
                        }
                        assertNull(connectionError, "eviction churn must not raise a QPACK connection error")
                        println("[Http3DockerInteropTests] OK — $total evicting requests round-tripped through aioquic/lsqpack")
                    }.getOrElse { why -> throw IllegalStateException("not connected: $why") }
                } catch (t: Throwable) {
                    if (connected) throw t // a post-handshake failure is a real eviction/QPACK regression
                    recordSkip(
                        Http3DockerInteropTests::class,
                        SkipReason.ServerNotRunning(
                            "$host:$port did not answer (${t.message}); start it with http3/docker-interop/run-server.sh",
                        ),
                        SkipGate.HostCannotProvideIt("the interop server container, which the lane starts"),
                    )
                }
            }
        }
}
