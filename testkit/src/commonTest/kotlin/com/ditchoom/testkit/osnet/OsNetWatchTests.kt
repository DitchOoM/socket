package com.ditchoom.testkit.osnet

import com.ditchoom.io.testkit.echo.DeviceSignals
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.testkit.ScriptedNetworkMonitor
import com.ditchoom.testkit.networkMonitorScript
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.trace.osnet.CellularData
import com.ditchoom.trace.osnet.CellularSignal
import com.ditchoom.trace.osnet.CellularStatus
import com.ditchoom.trace.osnet.OsNetworkFacts
import com.ditchoom.trace.osnet.OsNetworkReading
import com.ditchoom.trace.osnet.OsNetworkSource
import com.ditchoom.transport.network.netCapabilityEvent
import com.ditchoom.transport.network.toNetworkState
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [OsNetWatch] against a fake source and a scripted monitor: what a device reports, on any platform,
 * with no device.
 */
class OsNetWatchTests {
    /** A source whose reading the test moves, and which declares how it would learn of a change. */
    private class FakeSource(
        var reading: OsNetworkReading,
        override val cellularSignal: CellularSignal = CellularSignal.Signalled,
    ) : OsNetworkSource {
        var reads = 0

        override fun read(): OsNetworkReading {
            reads++
            return reading
        }
    }

    private class Recording {
        val lines = mutableListOf<String>()
        val events = mutableListOf<TraceEvent>()
        val sink = TraceSink { events += it }
    }

    private fun readingOf(facts: OsNetworkFacts) = OsNetworkReading(facts.cellular, facts.links)

    private fun watchOn(
        source: FakeSource,
        recording: Recording,
        clock: () -> Duration = { Duration.ZERO },
    ) = OsNetWatch(source, clock, { recording.lines += it }, recording.sink)

    @Test
    fun everyChangeRendersExactlyOneLineAndExactlyOneTraceEvent() {
        val recording = Recording()
        val source = FakeSource(readingOf(OsNetworkFixtures.registeredNoBearer))
        var now = Duration.ZERO
        val watch = watchOn(source, recording) { now }

        // The three states a phone really passes through in a lift: radio registered with no bearer,
        // Wi-Fi associating, Wi-Fi up — the ladder reads Offline, Offline, Routable.
        watch.sample(OsNetworkFixtures.registeredNoBearer.state.toNetworkState())
        now = 1.seconds
        source.reading = readingOf(OsNetworkFixtures.wifiScanning)
        watch.sample(OsNetworkFixtures.wifiScanning.state.toNetworkState())
        now = 2.seconds
        source.reading = readingOf(OsNetworkFixtures.wifiNoGlobalV6)
        watch.sample(OsNetworkFixtures.wifiNoGlobalV6.state.toNetworkState())

        assertEquals(
            listOf(
                "OS-NET ${OsNetworkFixtures.registeredNoBearer.line}",
                "OS-NET ${OsNetworkFixtures.wifiScanning.line}",
                "OS-NET ${OsNetworkFixtures.wifiNoGlobalV6.line}",
            ),
            recording.lines,
        )
        assertEquals(
            listOf<TraceEvent>(
                TraceEvent.OsNet(Duration.ZERO, OsNetworkFixtures.registeredNoBearer),
                TraceEvent.OsNet(1.seconds, OsNetworkFixtures.wifiScanning),
                TraceEvent.OsNet(2.seconds, OsNetworkFixtures.wifiNoGlobalV6),
            ),
            recording.events,
        )
    }

    /**
     * Adaptive pace snaps to the fast rate on a change of the device's network, so what counts as one
     * matters: the link coming up does, and a reading where only the address list moved — iOS
     * re-reports links every few seconds — must not, or the radio never gets to sleep.
     */
    @Test
    fun onlyAChangeOfNetworkStateSignalsTheDevice() {
        val recording = Recording()
        val signals = DeviceSignals()
        val registered = OsNetworkFixtures.registeredNoBearer
        val source = FakeSource(readingOf(registered))
        var now = Duration.ZERO
        val watch = OsNetWatch(source, { now }, { recording.lines += it }, recording.sink, signals)

        watch.sample(registered.state.toNetworkState())
        assertEquals(Duration.ZERO, signals.networkChangedAt)

        now = 5.seconds
        val addressesOnly = OsNetworkFacts(registered.state, registered.cellular, OsNetworkFixtures.wifiNoGlobalV6.links)
        source.reading = readingOf(addressesOnly)
        watch.sample(addressesOnly.state.toNetworkState())
        assertEquals(2, recording.lines.size, "the address change is still recorded: ${recording.lines}")
        assertEquals(Duration.ZERO, signals.networkChangedAt, "an address-only change is not a network change")

        now = 9.seconds
        source.reading = readingOf(OsNetworkFixtures.wifiNoGlobalV6)
        watch.sample(OsNetworkFixtures.wifiNoGlobalV6.state.toNetworkState())
        assertEquals(9.seconds, signals.networkChangedAt)
    }

    @Test
    fun aLabelledWatchNamesTheNetworkOnEveryLineAndTellsTheListener() {
        val recording = Recording()
        val told = mutableListOf<String>()
        val source = FakeSource(readingOf(OsNetworkFixtures.wifiNoGlobalV6))
        val watch =
            OsNetWatch(
                source,
                { Duration.ZERO },
                { recording.lines += it },
                recording.sink,
                label = NetworkLabel("s"),
                onChange = { _, label -> told += label!!.text },
            )

        watch.sample(OsNetworkFixtures.wifiNoGlobalV6.state.toNetworkState())

        val line = recording.lines.single()
        assertTrue(line.startsWith("OS-NET net=wifi/private/"), line)
        assertTrue(line.endsWith(OsNetworkFixtures.wifiNoGlobalV6.line), line)
        assertEquals(1, told.size)
        assertTrue(line.contains("net=${told.single()} "), line)
    }

    @Test
    fun aSampleThatFindsNothingChangedWritesNothingAtAll() {
        val recording = Recording()
        val source = FakeSource(readingOf(OsNetworkFixtures.wifiNoGlobalV6))
        val watch = watchOn(source, recording)

        repeat(21) { watch.sample(OsNetworkFixtures.wifiNoGlobalV6.state.toNetworkState()) }

        assertEquals(1, recording.lines.size, recording.lines.toString())
        assertEquals(1, recording.events.size)
        // It still LOOKED every time — a quiet log means the OS was quiet, not that nobody asked.
        assertEquals(21, source.reads)
    }

    @Test
    fun aChangeInACellularFieldAloneIsARecordedChange() {
        val recording = Recording()
        val registered = OsNetworkFixtures.registeredNoBearer
        val source = FakeSource(readingOf(registered))
        val watch = watchOn(source, recording)
        watch.sample(registered.state.toNetworkState())

        // Data roaming switched on: same rung, same links, a bearer where there was none. The ladder
        // sees nothing; this is the whole point of recording the radio.
        val connected =
            (registered.cellular as CellularStatus.Reported).let { r ->
                CellularStatus.Reported(
                    sim = r.sim,
                    registration = r.registration,
                    data = CellularData.Connected,
                    roaming = r.roaming,
                    bearer = r.bearer,
                    dataLine = r.dataLine,
                )
            }
        source.reading = OsNetworkReading(connected, registered.links)

        watch.sample(registered.state.toNetworkState())
        assertEquals(2, recording.lines.size)
        assertTrue(recording.lines[1].contains("data=Connected"), recording.lines[1])
    }

    @Test
    fun theSourceLineDeclaresWhatThisDeviceCanBeAsked() {
        val recording = Recording()
        val android = FakeSource(readingOf(OsNetworkFixtures.wifiNoGlobalV6), CellularSignal.Signalled)
        watchOn(android, recording)
            .declare(MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet))

        val desktop = FakeSource(OsNetworkReading(CellularStatus.NotReported, emptyList()), CellularSignal.NotReported)
        watchOn(desktop, recording)
            .declare(MonitorCapability(MonitorMechanism.Polled(5.seconds), ReachResolution.RouteOnly))

        assertEquals(
            listOf(
                "OS-NET-SOURCE monitor=PlatformSignalled/RouteAndInternet cellular=Signalled",
                "OS-NET-SOURCE monitor=Polled(5000000000)/RouteOnly cellular=NotReported",
            ),
            recording.lines,
        )
    }

    @Test
    fun theSourceLineSpellsTheCapabilityTheWayTheTraceCodecDoes() {
        val capabilities =
            listOf(
                MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet),
                MonitorCapability(MonitorMechanism.Static, ReachResolution.Asserted),
                MonitorCapability(MonitorMechanism.Unknown, ReachResolution.LinkOnly),
                MonitorCapability(MonitorMechanism.Polled(5.seconds), ReachResolution.RouteOnly),
            )
        for (capability in capabilities) {
            val recording = Recording()
            watchOn(FakeSource(OsNetworkReading(CellularStatus.NotReported, emptyList())), recording).declare(capability)
            // `... NET_CAP <mechanism> <resolution>` — the codec lives in :trace and is internal to it.
            val tokens = netCapabilityEvent(Duration.ZERO, capability).toString().split(' ')
            val at = tokens.indexOf("NET_CAP")
            assertTrue(at >= 0 && tokens.size == at + 3, "$tokens")
            val mechanism = tokens[at + 1]
            val resolution = tokens[at + 2]
            assertTrue(
                recording.lines.single().startsWith("OS-NET-SOURCE monitor=$mechanism/$resolution "),
                "${recording.lines} vs $mechanism/$resolution",
            )
        }
    }

    @Test
    fun aConnectionsOwnTraceIsSeededWithTheNetworkTheDeviceWasAlreadyOn() {
        val recording = Recording()
        val source = FakeSource(readingOf(OsNetworkFixtures.cellularWithGlobalV6))
        var now = Duration.ZERO
        val watch = watchOn(source, recording) { now }
        val connection = Recording()

        // Before the first sample there is nothing recorded, so nothing is seeded: a fabricated
        // baseline would be worse than none.
        watch.seed(connection.sink)
        assertEquals(emptyList<TraceEvent>(), connection.events)

        watch.sample(OsNetworkFixtures.cellularWithGlobalV6.state.toNetworkState())
        now = 30.seconds
        watch.seed(connection.sink)

        assertEquals(listOf<TraceEvent>(TraceEvent.OsNet(30.seconds, OsNetworkFixtures.cellularWithGlobalV6)), connection.events)
    }

    @Test
    fun followRecordsOneChangePerObservationIncludingTheChatterTheLadderDeDupesAway() =
        runTest {
            val recording = Recording()
            val source = FakeSource(readingOf(OsNetworkFixtures.wifiNoGlobalV6))
            val watch = watchOn(source, recording)
            val wifi = NetworkId.Link(NetworkKind.Wifi, 441492361229L)
            val script =
                networkMonitorScript(
                    capability = MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet),
                    initialState = NetworkState.Routable(wifi, InternetAccess.Observed.Pending),
                ) {
                    after(200.milliseconds) { state(NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)) }
                    // The same rung twice — a radio flapping while the fold lands back where it was.
                    // `state` publishes nothing here; `observations` does, and so must this record,
                    // because the OS reading underneath it moved.
                    after(200.milliseconds) { state(NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)) }
                }
            val monitor = ScriptedNetworkMonitor(script)

            val follower = backgroundScope.launch { watch.follow(monitor) }
            testScheduler.runCurrent()
            source.reading = readingOf(OsNetworkFixtures.wifiScanning)
            monitor.play()
            testScheduler.runCurrent()
            follower.cancel()

            val osNet = recording.lines.filter { it.startsWith("OS-NET ") }
            assertEquals(
                listOf(
                    // initial Pending, with the Wi-Fi reading the watch was constructed on
                    "OS-NET state=Routable|Link:Wifi:441492361229|Pending v4=SiteLocal v6=LinkLocal " +
                        "cell=Reported(sim=Ready,reg=InService,data=Disconnected,roaming=Roaming,bearer=Lte) " +
                        "links=wlan0=192.168.1.6,fe80::4c2a:8bff:fe31:9f10",
                    // Confirmed, by which time the links had dropped their address
                    "OS-NET state=Routable|Link:Wifi:441492361229|Confirmed v4=Absent v6=Absent " +
                        "cell=Reported(sim=Ready,reg=InService,data=Disconnected,roaming=Roaming,bearer=Lte) " +
                        "links=wlan0=-",
                ),
                osNet,
            )
            assertEquals("OS-NET-SOURCE monitor=PlatformSignalled/RouteAndInternet cellular=Signalled", recording.lines.first())
            // The repeated Confirmed observation was sampled and found unchanged: 3 observations, 2 records.
            assertEquals(3, source.reads)
        }
}
