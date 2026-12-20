@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.ObservationSequence
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LayerEvent
import com.ditchoom.sansio.LayerLane
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Where
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * How a recording names what a network monitor told: the layer is `network`, the one connection of a file that holds them speaks
 * [PROTOCOL] (the name `:testkit`'s `NetworkPeer` answers to), and each event is a line of the trace format
 * (`NET`, `NET_GAP`, `NET_CAP`), so a recording of a monitor and a trace file of one are read by the same tools.
 */
public object NetworkWire {
    /** The layer's name: the first word of every kind. */
    public const val LAYER: String = "network"

    /** The protocol of the connection that holds a monitor's states, as the connection list of a file names it. */
    public const val PROTOCOL: String = "network/1"

    internal const val LINE: String = "line"

    /** The session a monitor's facts are kept under: there is one monitor to a recording. */
    internal val SESSION: Where.Session = Where.Session("network")
}

/**
 * This monitor, with every state it tells recorded in [replaying] from now, in the order and at the times the recording keeps the calls
 * of the app's protocols: the monitor's capability, then each observation (the one it holds now first), and a gap line when the
 * platform lost some. The recording is read back by [NetworkRecordings] and played by `:testkit`'s `NetworkPeer`.
 *
 * The answer is [this] itself when [replaying] is [Replaying.Off]: nothing is built, and nothing listens. Otherwise the answer
 * delegates to this monitor and one collector runs in [scope]: cancel it (or [scope]) to stop recording. The recording keeps what the
 * monitor told, not why the system changed the network; a replay plays the states as hints, so it speeds a waiting session's timers and
 * closes nothing.
 *
 * ```
 * val monitor = NetworkMonitor.shared().recordedTo(replaying, scope)
 * val config = TransportConfig.Default.withNetworkMonitor { monitor }
 * ```
 */
public fun NetworkMonitor.recordedTo(
    replaying: Replaying,
    scope: CoroutineScope,
): NetworkMonitor =
    when (replaying) {
        Replaying.Off -> this
        is Replaying.On -> RecordedMonitor(this, replaying.lane(NetworkWire.SESSION, NetworkWire.LAYER), replaying.memory, scope)
    }

/** The connection list entry of a recording that holds a monitor's states ([recordedTo]); add it to the file's other connections. */
public fun NetworkRecordings.connection(): RecordedConnection = RecordedConnection(NetworkWire.SESSION, NetworkWire.PROTOCOL, Origin.Unknown)

private class RecordedMonitor(
    private val inner: NetworkMonitor,
    private val lane: LayerLane,
    private val memory: BufferFactory,
    scope: CoroutineScope,
) : NetworkMonitor by inner {
    init {
        scope.launch {
            tell(TraceEvent.NetCapability(Duration.ZERO, inner.capability.toTraced()))
            var opened = false
            var previous = ObservationSequence.None
            inner.observations.buffer(Channel.UNLIMITED).collect { observation ->
                when (observation) {
                    is NetworkObservation.Sequenced -> {
                        val dropped = if (opened) observation.sequence.droppedSince(previous) else 0L
                        opened = true
                        previous = observation.sequence
                        if (dropped > 0) tell(TraceEvent.NetGap(Duration.ZERO, dropped))
                        tell(TraceEvent.Net(Duration.ZERO, observation.state.toTraced()))
                    }
                    is NetworkObservation.Unsequenced -> tell(TraceEvent.Net(Duration.ZERO, observation.state.toTraced()))
                }
            }
        }
    }

    private fun tell(event: TraceEvent) {
        val text = event.toString()
        val line = memory.allocate((text.length * 3).bytes)
        line.writeText(text)
        line.resetForRead()
        lane.tell(NetworkWire.LINE, line, 0L)
        line.freeNativeMemory()
    }
}

/** The network monitors a recording holds ([recordedTo]), read back as the trace events they were told as. */
public object NetworkRecordings {
    /**
     * What the monitor told, in order, as [TraceEvent]s (`NET_CAP`, `NET_GAP`, `NET`) stamped with the recording's own times: those of a file
     * read back count from its first fact. Other layers' facts are left out. Hand them to `networkMonitorScriptFromTrace` for the script
     * a `ScriptedNetworkMonitor` plays, as for the trace file of a device.
     */
    public fun eventsOf(recording: Recording<*>): List<TraceEvent> {
        val events = ArrayList<TraceEvent>()
        for (kept in recording.all) {
            val fact = kept.fact
            if (fact !is LayerEvent || fact.at != NetworkWire.SESSION || fact.layerName != NetworkWire.LAYER) continue
            if (fact.event != NetworkWire.LINE) continue
            val text = fact.call.textOf(0)
            // The line carries the time it was told as zero: the recording's own stamp is the time.
            events += TraceEvent.parse("v1 ${kept.at.raw} ${text.substringAfter(' ').substringAfter(' ')}")
        }
        return events
    }
}
