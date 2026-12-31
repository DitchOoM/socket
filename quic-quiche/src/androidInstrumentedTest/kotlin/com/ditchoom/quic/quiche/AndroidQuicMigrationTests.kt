package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.fold
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.netctrl.NetCtrlResponse
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Network migration tests using a host-side [NetworkControl] server.
 *
 * The host server executes `adb shell su 0 <iptables/tc/settings>` commands.
 * Run via `./gradlew :quic-quiche:androidQuicIntegrationTest`, which starts
 * both the QUIC echo server and the network control server on the host and carries
 * each one's device-reachable address down as instrumentation arguments — the two
 * addresses differ, because the control channel rides an `adb reverse tcp:` mapping
 * and the UDP echo harness cannot (see [HarnessEndpoints]).
 *
 * Requires: rooted emulator (`adb root`).
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicMigrationTests {
    private lateinit var server: HarnessEndpoint

    private val testQuicOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    private var networkControl: NetworkControl? = null

    /**
     * Both harness servers, each resolved and each failing in its own name.
     *
     * The predecessor was `assumeTrue("Network control server not available", isAvailable())` beside
     * a hardcoded `10.0.2.2` QUIC address — so on real hardware all five tests vanished into a green
     * run without either address ever being printed.
     */
    @Before
    fun checkPrerequisites() {
        server = HarnessEndpoints.quicEcho.addressOrSkip(AndroidQuicMigrationTests::class).endpoint
        val ctrl = HarnessEndpoints.netCtrl.addressOrSkip(AndroidQuicMigrationTests::class)
        val client = NetworkControl(ctrl.endpoint)
        // Assigned before the probe so @After closes the socket even when the probe is what fails.
        networkControl = client
        val failure = client.probe()
        if (failure != null) ctrl.skipUnanswered(AndroidQuicMigrationTests::class, failure)

        // The server answering is not the server being ABLE to impair anything (#389). Every
        // impairment runs as `adb shell su 0 …`; on a device without root each fails, and the server
        // used to log that as non-fatal and reply Ok — so all five of these tests passed on a
        // physical SM-F956U1 with no UDP blocked, no latency added and airplane mode never toggled.
        // A vacuous pass is worse than a skip: a skip is at least countable.
        //
        // HostCannotProvideIt on purpose: a lane cannot root a handset, so this must not turn a
        // SOCKET_REQUIRE_ALL_TESTS=1 run red — it must be *counted*, and the reason must name the
        // capability rather than the symptom.
        when (val capability = client.queryImpairment()) {
            is NetCtrlResponse.ImpairmentAvailable -> Unit
            is NetCtrlResponse.ImpairmentUnavailable -> {
                recordSkip(
                    AndroidQuicMigrationTests::class,
                    SkipReason.HostBehaviourDiffers(capability.why),
                    SkipGate.HostCannotProvideIt("a rooted device (`su 0`) for iptables/tc/airplane-mode impairment"),
                )
                assumeTrue(capability.why, false)
            }
            else ->
                fail(
                    "the control server answered QueryImpairment with $capability — it can only be " +
                        "ImpairmentAvailable or ImpairmentUnavailable, so this is a host/device version skew",
                )
        }
    }

    @After
    fun cleanup() {
        networkControl?.close()
        networkControl = null
    }

    /** The control channel, which [checkPrerequisites] has already proven answers. */
    private val control: NetworkControl
        get() = checkNotNull(networkControl) { "checkPrerequisites did not run" }

    private suspend fun <R> withServerConnection(
        options: QuicClientOptions = testQuicOptions,
        block: suspend (QuicConnection) -> R,
    ): R =
        connectQuicOnCore(Dial(server.host, server.port), options, TransportConfig.Default.leaked(), 15.seconds, block)
            .getOrElse { throw AssertionError("not connected to the harness: $it") }

    /** One bidirectional stream of [connection] for [block]. */
    private suspend fun <R> withStream(
        connection: QuicConnection,
        block: suspend (QuicStream) -> R,
    ): R = connection.openStream { block(this) }.getOrElse { throw AssertionError("no stream: $it") }

    /**
     * Each UDP-block test asserts its premise before its conclusion: the block dropped this app's
     * datagrams (the host's DROP counter moved, and what was sent during it went unanswered). Without
     * that, a block that never reached the app's traffic passes every one of these tests on a healthy
     * network (#702).
     */
    private fun assertTheBlockDroppedTheAppsDatagrams() {
        val drops = control.udpDrops()
        if (drops.ipv4Packets + drops.ipv6Packets == 0L) {
            fail("the UDP block dropped none of this app's datagrams, so the test would run on a healthy network.\n${drops.outputChains}")
        }
    }

    /**
     * A counted skip when the host answers that this device cannot delay its packets: the API 28 image's kernel and
     * `tc` have no `netem` qdisc, a property of that image that no lane setting can add. Asked before any `tc`
     * command runs, so a missing qdisc is never a failed impairment.
     */
    private fun skipUnlessLatencyCanBeAdded() {
        when (val capability = control.queryLatencyImpairment()) {
            is NetCtrlResponse.ImpairmentAvailable -> Unit
            is NetCtrlResponse.ImpairmentUnavailable -> {
                recordSkip(
                    AndroidQuicMigrationTests::class,
                    SkipReason.HostBehaviourDiffers(capability.why),
                    SkipGate.HostCannotProvideIt("a device kernel and tc with the netem qdisc for latency impairment"),
                )
                assumeTrue(capability.why, false)
            }
            else ->
                fail(
                    "the control server answered QueryLatencyImpairment with $capability — it can only be " +
                        "ImpairmentAvailable or ImpairmentUnavailable, so this is a host/device version skew",
                )
        }
    }

    private suspend fun QuicStream.sendText(payload: String) {
        val out = BufferFactory.Default.allocate(payload.length.bytes)
        try {
            out.writeText(payload)
            out.resetForRead()
            assertEquals<StreamWrite>(
                StreamWrite.Written,
                send.seam.write(out, policy = Deadline.Within(5.seconds)),
                "'$payload' was not written",
            )
        } finally {
            out.freeNativeMemory()
        }
    }

    private suspend fun QuicStream.receiveText(deadline: Duration): ScopedRead<String> =
        receive.seam.read(Deadline.Within(deadline)) { it.readText(it.remaining()) }

    private suspend fun QuicStream.assertEchoes(payload: String) {
        sendText(payload)
        assertEquals(payload, receiveText(5.seconds).getOrElse { throw AssertionError("no echo of '$payload': $it") })
    }

    /** Nothing may come back while the block holds: the echo of what was sent during it is dropped. */
    private suspend fun QuicStream.assertNothingArrivesFor(window: Duration) {
        receiveText(window).fold(
            { arrived -> fail("the peer answered through the UDP block: $arrived") },
            { why -> if (why != ScopedRead.DeadlinePassed) fail("the stream ended during the block: $why") },
        )
    }

    @Test
    fun connectionSurvivesTemporaryNetworkLoss() =
        recordedBlocking(Dispatchers.IO) {
            // Keep-alive PINGs are what the block drops here; the connection must outlive them.
            withServerConnection(
                testQuicOptions.withKeepAlive((KeepAlivePolicy.Every.of(500.milliseconds) as KeepAlivePolicy.Every.Made.Ok).policy),
            ) { connection ->
                withStream(connection) { stream ->
                    stream.assertEchoes("before")
                    control.blockUdp()
                    stream.assertNothingArrivesFor(2.seconds)
                    assertTheBlockDroppedTheAppsDatagrams()
                    control.unblockUdp()
                    stream.assertEchoes("after")
                }
            }
        }

    @Test
    fun connectionTimesOutOnProlongedLoss(): Unit =
        recordedBlocking(Dispatchers.IO) {
            // Keep-alive would hold an unimpaired connection open indefinitely, so an idle-out is the block's doing. A
            // connection that moves on its own would answer the silent path with a fresh port first; the idle timeout is
            // what this test holds, so it does not move.
            val options =
                testQuicOptions
                    .withIdleTimeout((IdleTimeout.After.of(3.seconds) as IdleTimeout.After.Made.Ok).timeout)
                    .withMigration(ClientMigration.Never)
                    .withKeepAlive((KeepAlivePolicy.Every.of(500.milliseconds) as KeepAlivePolicy.Every.Made.Ok).policy)
            val ended =
                withServerConnection(options) { connection ->
                    withStream(connection) { stream ->
                        stream.assertEchoes("before")
                        control.blockUdp()
                        stream.sendText("during")
                        stream.receiveText(30.seconds).fold(
                            { throw AssertionError("the echo of a write made during the block arrived: $it") },
                            { it },
                        )
                    }
                }
            assertTheBlockDroppedTheAppsDatagrams()
            assertIs<QuicConnectionEnd.TimedOut.Idle>(assertIs<ScopedRead.End.ConnectionEnded>(ended).end)
        }

    @Test
    fun dataFlowResumesAfterNetworkRecovery() =
        recordedBlocking(Dispatchers.IO) {
            withServerConnection { connection ->
                withStream(connection) { stream ->
                    stream.assertEchoes("part1")
                    control.blockUdp()
                    stream.sendText("part2")
                    stream.assertNothingArrivesFor(1.seconds)
                    assertTheBlockDroppedTheAppsDatagrams()
                    control.unblockUdp()
                    // Retransmission carries part2 once the block lifts, and its echo arrives.
                    assertEquals("part2", stream.receiveText(10.seconds).getOrElse { throw AssertionError("no echo of part2: $it") })
                }
            }
        }

    @Test
    fun connectionWithHighLatency() =
        recordedBlocking(Dispatchers.IO) {
            // Asked before connecting, so a missing capability skips outside the connection's block.
            skipUnlessLatencyCanBeAdded()
            withServerConnection { connection ->
                control.addLatency(500)
                delay(1.seconds)
                try {
                    withStream(connection) { stream -> stream.assertEchoes("test") }
                } finally {
                    control.removeLatency()
                }
            }
        }

    /**
     * The connection may or may not outlive the outage; what this test holds is that the outage
     * happened and that the device is back on the network before the next test connects.
     */
    @Test
    fun airplaneModeToggle() =
        recordedBlocking(Dispatchers.IO) {
            DeviceNetworkWatch(InstrumentationRegistry.getInstrumentation().targetContext, server).use { device ->
                try {
                    // The outage may end the connection; the block runs on to its return either way.
                    withServerConnection {
                        control.airplaneModeOn(recoveryDelayMs = AIRPLANE_RECOVERY_DELAY.inWholeMilliseconds)
                        device.awaitAirplaneMode(AirplaneMode.On, bound = 5.seconds)
                        device.awaitAirplaneMode(AirplaneMode.Off, bound = AIRPLANE_RECOVERY_DELAY + 10.seconds)
                    }
                } finally {
                    device.awaitAirplaneMode(AirplaneMode.Off, bound = AIRPLANE_RECOVERY_DELAY + 10.seconds)
                    device.awaitRouteToHarness(bound = 30.seconds)
                    control.reconnect()
                }
            }
        }

    private companion object {
        val AIRPLANE_RECOVERY_DELAY = 5.seconds
    }
}
