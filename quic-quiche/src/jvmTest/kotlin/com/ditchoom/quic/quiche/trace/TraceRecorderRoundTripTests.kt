package com.ditchoom.quic.quiche.trace

import com.ditchoom.address.Port
import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.LocalAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.transport.network.netCapabilityEvent
import com.ditchoom.transport.network.netEvent
import com.ditchoom.transport.trace.TraceEvent
import com.ditchoom.transport.trace.TraceMigrationOutcome
import com.ditchoom.transport.trace.TraceMigrationTrigger
import com.ditchoom.transport.trace.TracePath
import com.ditchoom.transport.trace.TraceSilencePhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.transport.Liveness as TransportLiveness

/**
 * The trace line grammar round trip (RFC_DETERMINISTIC_SIMULATION.md §5): every input and observation event survives
 * `parse(emit(e)) == e`, so a recording parses back typed.
 */
class TraceRecorderRoundTripTests {
    @Test
    fun every_input_event_type_roundtrips_through_the_line_format() {
        val events =
            listOf<TraceEvent>(
                TraceEvent.DgramIn(0L.nanoseconds, 4.bytes, null, "c0ffee00"),
                TraceEvent.DgramIn(1_000L.nanoseconds, 2.bytes, TracePath(IpFamily.V4, 4433, 0L, 0x7f000001L), "beef"),
                TraceEvent.Error(2_000L.nanoseconds, "SimIoException", "ENETDOWN: network is down"),
                TraceEvent.Error(3_000L.nanoseconds, "QuicCloseException", ""),
                // Every rung of the ladder, and every InternetAccess verdict, through the line format.
                netEvent(4_000L.nanoseconds, NetworkState.Unknown),
                netEvent(5_000L.nanoseconds, NetworkState.Offline),
                netEvent(6_000L.nanoseconds, NetworkState.LinkLocal(NetworkId.Unidentified)),
                netEvent(
                    7_000L.nanoseconds,
                    NetworkState.Routable(NetworkId.KindOnly(NetworkKind.Cellular), InternetAccess.Unobserved),
                ),
                netEvent(
                    8_000L.nanoseconds,
                    NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, -42L), InternetAccess.Observed.Confirmed),
                ),
                netEvent(9_000L.nanoseconds, NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Observed.Pending)),
                netEvent(10_000L.nanoseconds, NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Observed.Limited)),
                netEvent(
                    11_000L.nanoseconds,
                    NetworkState.Routable(
                        NetworkId.Unidentified,
                        InternetAccess.Observed.Blocked(BlockReason.CaptivePortal),
                    ),
                ),
                netEvent(
                    12_000L.nanoseconds,
                    NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Observed.Blocked(BlockReason.Suspended)),
                ),
                netEvent(
                    13_000L.nanoseconds,
                    NetworkState.LinkLocal(
                        NetworkId.Link(
                            NetworkKind.Vpn(setOf(NetworkKind.Cellular, NetworkKind.Other("weird label (x, y): z"))),
                            7L,
                        ),
                    ),
                ),
                // A recorded observation-sequence gap: the losses that happened before the NET after it.
                TraceEvent.NetGap(13_500L.nanoseconds, dropped = 36),
                netCapabilityEvent(
                    14_000L.nanoseconds,
                    MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet),
                ),
                netCapabilityEvent(
                    15_000L.nanoseconds,
                    MonitorCapability(MonitorMechanism.Polled(5.seconds), ReachResolution.LinkOnly),
                ),
                TraceEvent.Liveness(16_000L.nanoseconds, TransportLiveness.Result.Dead),
            )
        val lines = mutableListOf<String>()
        val recorder = QuicTraceRecorder({ e -> lines += e.toString() }, Clocks.System.marks.markNow())
        events.forEach { recorder.record(it) }
        assertEquals(events, TraceEvent.parseAll(lines))
        // Observation events round-trip too (tooling reads whole traces back).
        val observations =
            listOf<TraceEvent>(
                TraceEvent.DgramOut(20_000L.nanoseconds, 3.bytes, null, "aabbcc"),
                TraceEvent.State(21_000L.nanoseconds, "Established", "h3"),
                TraceEvent.State(22_000L.nanoseconds, "Closed", "IdleTimeout (0x-1)"),
                TraceEvent.PathState(23_000L.nanoseconds, "Probing", LocalAddress.of(SocketAddress(IpAddress("10.0.0.2"), Port(4444)))),
                TraceEvent.PathState(24_000L.nanoseconds, "None", LocalAddress.Unknown),
                // Both triggers, and outcomes from either side of the sealed hierarchy.
                TraceEvent.Migration(25_000L.nanoseconds, TraceMigrationTrigger.LinkChanged, 1, TraceMigrationOutcome.Succeeded),
                TraceEvent.Migration(
                    26_000L.nanoseconds,
                    TraceMigrationTrigger.PathStoppedAnswering,
                    7,
                    TraceMigrationOutcome.NoSpareConnectionId,
                ),
                // Every phase, including a tally only the patience ceiling could have declared.
                TraceEvent.Silence(27_000L.nanoseconds, TraceSilencePhase.None, 0, Duration.ZERO),
                TraceEvent.Silence(28_000L.nanoseconds, TraceSilencePhase.Building, 3, 1_500_000_000L.nanoseconds),
                TraceEvent.Silence(29_000L.nanoseconds, TraceSilencePhase.Declared, 4, 3_695_000_000L.nanoseconds),
                TraceEvent.Silence(30_000L.nanoseconds, TraceSilencePhase.Declared, 2, 4_000_000_000L.nanoseconds),
            )
        val obsLines = mutableListOf<String>()
        QuicTraceRecorder({ e -> obsLines += e.toString() }, Clocks.System.marks.markNow()).also { r ->
            observations.forEach { r.record(it) }
        }
        assertEquals(observations, TraceEvent.parseAll(obsLines))
    }
}
