@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.trace

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.trace.net.TracedBlockReason
import com.ditchoom.trace.net.TracedCapability
import com.ditchoom.trace.net.TracedInternetAccess
import com.ditchoom.trace.net.TracedMechanism
import com.ditchoom.trace.net.TracedNetworkId
import com.ditchoom.trace.net.TracedNetworkKind
import com.ditchoom.trace.net.TracedNetworkState
import com.ditchoom.trace.net.TracedResolution
import com.ditchoom.trace.osnet.decodeOsNetworkFacts
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import com.ditchoom.transport.Liveness as TransportLiveness

// The v1 trace line codec — one line per TraceEvent, versioned, single-line, space-delimited.
// The full grammar is documented on `QuicTraceRecorder`; [TraceEvent.parse] is the public decode
// entry point. encode/decode are exact inverses for every event type (`decode(encode(e)) == e`),
// which the round-trip tests assert for the input-event subset. Each TraceEvent.toString() routes
// here, so the string is only ever the sink serialization boundary — the typed event is canonical.
//
// `v1` grows by kinds only: a kind's fields keep their number and meaning, and what they cannot say gets a kind of its own. So a
// reader needs no newer version to read a newer file: a kind it does not know is a [TraceEvent.Unrecognized], counted, not lost.
// Another version is a grammar this reader cannot split into lines of kinds, and is refused.

internal fun encodeTraceLine(event: TraceEvent): String =
    buildString {
        append("v1 ")
        append(event.at.inWholeNanoseconds)
        append(' ')
        when (event) {
            is TraceEvent.DgramOut -> {
                append("DGRAM_OUT ")
                append(event.len.inWholeBytes)
                append(' ')
                append(encodeTracePath(event.path))
                append(' ')
                append(event.payloadHex)
            }
            is TraceEvent.DgramIn -> {
                append("DGRAM_IN ")
                append(event.len.inWholeBytes)
                append(' ')
                append(encodeTracePath(event.path))
                append(' ')
                append(event.payloadHex)
            }
            is TraceEvent.DgramOverwritten -> {
                append(
                    when (event.direction) {
                        TraceDirection.In -> "DGRAM_IN_OVERWRITTEN "
                        TraceDirection.Out -> "DGRAM_OUT_OVERWRITTEN "
                    },
                )
                append(event.len.inWholeBytes)
                append(' ')
                append(encodeTracePath(event.path))
            }
            is TraceEvent.State -> {
                append("STATE ")
                append(event.name)
                event.detail?.let {
                    append(' ')
                    append(flattenLine(it))
                }
            }
            is TraceEvent.PathState -> {
                append("PATH_STATE ")
                append(event.phase)
                append(' ')
                event.local.fold(
                    known = {
                        append(it.ip.toString())
                        append(' ')
                        append(it.port.number)
                    },
                    unknown = { append("- 0") },
                )
            }
            is TraceEvent.StreamLoss -> {
                append("STREAM_LOSS ")
                append(event.streamId)
                append(' ')
                append(event.bytes.inWholeBytes)
                append(' ')
                append(event.cause)
            }
            is TraceEvent.Error -> {
                append("ERROR ")
                append(event.type)
                append(' ')
                append(flattenLine(event.message))
            }
            is TraceEvent.Drop -> {
                append("DROP ")
                append(event.type)
                append(' ')
                append(flattenLine(event.message))
            }
            is TraceEvent.Stats -> {
                val s = event.stats
                append("STATS ")
                append(s.validationState).append(' ')
                append(if (s.active) 1 else 0).append(' ')
                append(s.recv).append(' ')
                append(s.sent).append(' ')
                append(s.lost).append(' ')
                append(s.retrans).append(' ')
                append(s.totalPtoCount).append(' ')
                append(s.rtt.inWholeNanoseconds).append(' ')
                append(s.minRtt.inWholeNanoseconds).append(' ')
                append(s.maxRtt.inWholeNanoseconds).append(' ')
                append(s.rttvar.inWholeNanoseconds).append(' ')
                append(s.cwnd).append(' ')
                append(s.sentBytes.inWholeBytes).append(' ')
                append(s.recvBytes.inWholeBytes).append(' ')
                append(s.lostBytes.inWholeBytes).append(' ')
                append(s.streamRetransBytes.inWholeBytes).append(' ')
                append(s.pmtu.inWholeBytes).append(' ')
                append(s.deliveryRate)
            }
            is TraceEvent.Migration -> {
                append("MIGRATION ")
                append(event.trigger.name).append(' ')
                append(event.attempt).append(' ')
                append(event.outcome.name)
            }
            is TraceEvent.Silence -> {
                append("SILENCE ")
                append(event.phase.name).append(' ')
                append(event.expiries).append(' ')
                append(event.elapsed.inWholeNanoseconds)
            }
            is TraceEvent.Net -> {
                append("NET ")
                append(encodeNetworkState(event.state))
            }
            is TraceEvent.NetGap -> {
                append("NET_GAP ")
                append(event.dropped)
            }
            is TraceEvent.OsNet -> {
                append("OS_NET ")
                append(event.facts.line)
            }
            is TraceEvent.NetCapability -> {
                append("NET_CAP ")
                append(encodeMechanism(event.capability.mechanism))
                append(' ')
                append(encodeResolution(event.capability.resolution))
            }
            is TraceEvent.Liveness -> {
                append("LIVENESS ")
                append(event.result.name)
            }
            is TraceEvent.QlogUnavailable -> {
                append("QLOG_UNAVAILABLE ")
                append(flattenLine(event.path.text))
            }
            is TraceEvent.QlogRefused -> {
                append("QLOG_REFUSED ")
                append(flattenLine(event.path.text))
            }
            is TraceEvent.TrafficSecretsRefused -> {
                append("TRAFFIC_SECRETS_REFUSED ")
                append(flattenLine(event.path.text))
            }
            is TraceEvent.TimerFired -> append("TIMER_FIRED")
            is TraceEvent.Op -> {
                append("OP ")
                append(event.stage).append(' ')
                append(event.operation).append(' ')
                append(event.id).append(' ')
                append(event.streamId).append(' ')
                append(event.detail).append(' ')
                append(event.value)
            }
            is TraceEvent.HandOff -> {
                append("HANDOFF ")
                append(event.len.inWholeBytes).append(' ')
                append(event.outcome).append(' ')
                append(event.heldFor.inWholeNanoseconds).append(' ')
                append(event.tag)
            }
            is TraceEvent.SendGate -> {
                append("SEND_GATE ")
                append(event.state).append(' ')
                append(event.pending)
            }
            is TraceEvent.Wake -> {
                append("WAKE ")
                append(event.cause).append(' ')
                append(event.waited.inWholeNanoseconds)
            }
            is TraceEvent.StreamWrite -> {
                append("STREAM_WRITE ")
                append(event.streamId).append(' ')
                append(event.offered).append(' ')
                append(event.taken).append(' ')
                append(event.end)
            }
            is TraceEvent.CloseAsked -> {
                append("CLOSE_ASKED ")
                append(event.space).append(' ')
                append(event.code)
            }
            is TraceEvent.Pass -> {
                append("PASS ")
                append(event.datagrams).append(' ')
                append(event.ended)
            }
            is TraceEvent.IdIssued -> {
                append("ID_ISSUED ")
                append(event.seq)
                append(' ')
                append(event.atLimit)
            }
            is TraceEvent.DriverCall -> {
                append("CALL ")
                append(event.call).append(' ')
                append(event.path).append(' ')
                append(event.a).append(' ')
                append(event.b)
            }
            is TraceEvent.StreamOwed -> {
                append("STREAM_OWED ")
                append(event.moment).append(' ')
                append(event.streamId).append(' ')
                append(event.written).append(' ')
                append(event.sent).append(' ')
                append(event.acked)
            }
            is TraceEvent.AcksAtClose -> {
                append("ACKS_AT_CLOSE ")
                append(event.ackInClose).append(' ')
                append(event.packetNumbers).append(' ')
                append(event.packetsSent).append(' ')
                append(event.packetsReceived).append(' ')
                append(event.packetsLost).append(' ')
                append(event.bytesAcked)
            }
            is TraceEvent.Unrecognized -> {
                append(event.kind)
                if (event.fields.isNotEmpty()) append(' ').append(event.fields)
            }
        }
    }

/** A trace line whose event carries the wrong number of fields; still an [IllegalArgumentException] for [TraceEvent.parse] callers. */
internal class TraceLineFieldCount(
    val event: String,
    val expected: Int,
    val got: Int,
    val line: String,
) : IllegalArgumentException()

/** A trace line whose third word is no kind: not a line any recorder writes; still an [IllegalArgumentException] for [TraceEvent.parse] callers. */
internal class TraceKindMalformed(
    val kind: String,
    val line: String,
) : IllegalArgumentException()

/** How every kind is written, those of recorders newer than this reader too. */
private val KIND = Regex("[A-Z][A-Z0-9_]*")

/** A trace path whose family is neither 4 nor 6; still an [IllegalArgumentException] for [TraceEvent.parse] callers. */
internal class TracePathFamilyMalformed(
    val family: String,
    val path: String,
) : IllegalArgumentException()

/** The event about the file named by [text]. A recording of an older version may hold a name no file can have: its line is kept as it is. */
private inline fun ofFile(
    at: Duration,
    kind: String,
    text: String,
    event: (Duration, FilePath) -> TraceEvent,
): TraceEvent = FilePath.of(text).fold({ event(at, it) }, { TraceEvent.Unrecognized(at, kind, text) })

internal fun decodeTraceLine(line: String): TraceEvent {
    val afterVersion =
        line.removePrefix("v1 ").also {
            require(it !== line) { "unsupported trace line (expected 'v1 ' prefix): $line" }
        }
    val tEnd = afterVersion.indexOf(' ')
    require(tEnd > 0) { "malformed trace line (no timestamp): $line" }
    val at = afterVersion.substring(0, tEnd).toLong().nanoseconds
    val rest = afterVersion.substring(tEnd + 1)
    val evEnd = rest.indexOf(' ')
    val eventName = if (evEnd < 0) rest else rest.substring(0, evEnd)
    val fields = if (evEnd < 0) "" else rest.substring(evEnd + 1)
    return when (eventName) {
        "DGRAM_OUT", "DGRAM_IN" -> {
            val (lenStr, pathStr, hex) = fields.split(' ', limit = 3)
            val len = lenStr.toLong().bytes
            require(
                hex.length.toLong() == len.inWholeBytes * 2,
            ) { "DGRAM payload hex length ${hex.length} != 2*len (${len.inWholeBytes}): $line" }
            val path = decodeTracePath(pathStr)
            if (eventName == "DGRAM_OUT") {
                TraceEvent.DgramOut(at, len, path, hex)
            } else {
                TraceEvent.DgramIn(at, len, path, hex)
            }
        }
        // A kind of its own, so a DGRAM_IN/DGRAM_OUT line always carries its bytes.
        "DGRAM_IN_OVERWRITTEN", "DGRAM_OUT_OVERWRITTEN" -> {
            val (lenStr, pathStr) = fields.split(' ', limit = 2)
            val direction = if (eventName == "DGRAM_IN_OVERWRITTEN") TraceDirection.In else TraceDirection.Out
            TraceEvent.DgramOverwritten(at, direction, lenStr.toLong().bytes, decodeTracePath(pathStr))
        }
        "STATE" -> {
            val sp = fields.indexOf(' ')
            if (sp < 0) {
                TraceEvent.State(at, fields, null)
            } else {
                TraceEvent.State(at, fields.substring(0, sp), fields.substring(sp + 1))
            }
        }
        "PATH_STATE" -> {
            val (phase, host, port) = fields.split(' ', limit = 3)
            val local =
                if (host == "-") {
                    LocalAddress.Unknown
                } else {
                    LocalAddress.of(SocketAddress(IpAddress(host), Port(port.toInt())))
                }
            TraceEvent.PathState(at, phase, local)
        }
        "STREAM_LOSS" -> {
            val f = fields.split(' ')
            require(f.size == 3) { "STREAM_LOSS expects 3 fields, got ${f.size}: $line" }
            TraceEvent.StreamLoss(at, streamId = f[0].toLong(), bytes = f[1].toLong().bytes, cause = f[2])
        }
        "ERROR" -> {
            val sp = fields.indexOf(' ')
            if (sp < 0) {
                TraceEvent.Error(at, fields, "")
            } else {
                TraceEvent.Error(at, fields.substring(0, sp), fields.substring(sp + 1))
            }
        }
        "DROP" -> {
            val sp = fields.indexOf(' ')
            if (sp < 0) {
                TraceEvent.Drop(at, fields, "")
            } else {
                TraceEvent.Drop(at, fields.substring(0, sp), fields.substring(sp + 1))
            }
        }
        "STATS" -> {
            val f = fields.split(' ')
            require(f.size == 18) { "STATS expects 18 fields, got ${f.size}: $line" }
            TraceEvent.Stats(
                at,
                TracePathStats(
                    validationState = f[0].toLong(),
                    active = f[1] == "1",
                    recv = f[2].toLong(),
                    sent = f[3].toLong(),
                    lost = f[4].toLong(),
                    retrans = f[5].toLong(),
                    totalPtoCount = f[6].toLong(),
                    rtt = f[7].toLong().nanoseconds,
                    minRtt = f[8].toLong().nanoseconds,
                    maxRtt = f[9].toLong().nanoseconds,
                    rttvar = f[10].toLong().nanoseconds,
                    cwnd = f[11].toLong(),
                    sentBytes = f[12].toLong().bytes,
                    recvBytes = f[13].toLong().bytes,
                    lostBytes = f[14].toLong().bytes,
                    streamRetransBytes = f[15].toLong().bytes,
                    pmtu = f[16].toLong().bytes,
                    deliveryRate = f[17].toLong(),
                ),
            )
        }
        "MIGRATION" -> {
            val (trigger, attempt, outcome) = fields.split(' ', limit = 3)
            TraceEvent.Migration(
                at,
                TraceMigrationTrigger.valueOf(trigger),
                attempt.toInt(),
                TraceMigrationOutcome.valueOf(outcome),
            )
        }
        "SILENCE" -> {
            val (phase, expiries, elapsed) = fields.split(' ', limit = 3)
            TraceEvent.Silence(at, TraceSilencePhase.valueOf(phase), expiries.toLong(), elapsed.toLong().nanoseconds)
        }
        "NET" -> TraceEvent.Net(at, decodeNetworkState(fields))
        // A trace without gap lines makes no claim: no zero is made up for it.
        "NET_GAP" -> TraceEvent.NetGap(at, fields.toLong())
        // Its fields are `key=value`, so one added later does not shift those already written.
        "OS_NET" -> TraceEvent.OsNet(at, decodeOsNetworkFacts(fields))
        "NET_CAP" -> {
            val (mechanism, resolution) = fields.split(' ', limit = 2)
            TraceEvent.NetCapability(at, TracedCapability(decodeMechanism(mechanism), decodeResolution(resolution)))
        }
        "LIVENESS" -> TraceEvent.Liveness(at, TransportLiveness.Result.valueOf(fields))
        "QLOG_REFUSED" -> ofFile(at, eventName, fields, TraceEvent::QlogRefused)
        "QLOG_UNAVAILABLE" -> ofFile(at, eventName, fields, TraceEvent::QlogUnavailable)
        "TRAFFIC_SECRETS_REFUSED" -> ofFile(at, eventName, fields, TraceEvent::TrafficSecretsRefused)
        "TIMER_FIRED" -> TraceEvent.TimerFired(at)
        "OP" -> {
            val f = fields.split(' ')
            require(f.size == 6) { "OP expects 6 fields, got ${f.size}: $line" }
            TraceEvent.Op(at, f[0], f[1], f[2].toInt(), f[3].toLong(), f[4], f[5].toLong())
        }
        "HANDOFF" -> {
            val f = fields.split(' ')
            require(f.size == 4) { "HANDOFF expects 4 fields, got ${f.size}: $line" }
            TraceEvent.HandOff(at, f[0].toLong().bytes, f[1], f[2].toLong().nanoseconds, HandOffTag.of(f[3]))
        }
        "SEND_GATE" -> {
            val f = fields.split(' ')
            require(f.size == 2) { "SEND_GATE expects 2 fields, got ${f.size}: $line" }
            TraceEvent.SendGate(at, f[0], f[1].toInt())
        }
        "WAKE" -> {
            val f = fields.split(' ')
            require(f.size == 2) { "WAKE expects 2 fields, got ${f.size}: $line" }
            TraceEvent.Wake(at, f[0], f[1].toLong().nanoseconds)
        }
        "STREAM_WRITE" -> {
            val f = fields.split(' ')
            require(f.size == 4) { "STREAM_WRITE expects 4 fields, got ${f.size}: $line" }
            TraceEvent.StreamWrite(at, f[0].toLong(), f[1].toInt(), f[2].toInt(), f[3])
        }
        "CLOSE_ASKED" -> {
            val f = fields.split(' ')
            require(f.size == 2) { "CLOSE_ASKED expects 2 fields, got ${f.size}: $line" }
            TraceEvent.CloseAsked(at, f[0], f[1].toLong())
        }
        "PASS" -> {
            val f = fields.split(' ')
            require(f.size == 2) { "PASS expects 2 fields, got ${f.size}: $line" }
            TraceEvent.Pass(at, f[0].toInt(), f[1])
        }
        "ID_ISSUED" -> {
            val f = fields.split(' ')
            require(f.size == 2) { "ID_ISSUED expects 2 fields, got ${f.size}: $line" }
            TraceEvent.IdIssued(at, f[0].toLong(), f[1])
        }
        "CALL" -> {
            val f = fields.split(' ')
            if (f.size != 4) throw TraceLineFieldCount("CALL", expected = 4, got = f.size, line = line)
            TraceEvent.DriverCall(at, f[0], f[1].toInt(), f[2].toLong(), f[3].toLong())
        }
        "STREAM_OWED" -> {
            val f = fields.split(' ')
            if (f.size != 5) throw TraceLineFieldCount("STREAM_OWED", expected = 5, got = f.size, line = line)
            TraceEvent.StreamOwed(at, f[0], f[1].toLong(), f[2].toLong(), f[3].toLong(), f[4].toLong())
        }
        "ACKS_AT_CLOSE" -> {
            val f = fields.split(' ')
            if (f.size != 6) throw TraceLineFieldCount("ACKS_AT_CLOSE", expected = 6, got = f.size, line = line)
            TraceEvent.AcksAtClose(at, f[0], f[1], f[2].toLong(), f[3].toLong(), f[4].toLong(), f[5].toLong())
        }
        else -> {
            if (!KIND.matches(eventName)) throw TraceKindMalformed(eventName, line)
            TraceEvent.Unrecognized(at, eventName, fields)
        }
    }
}

/** Newlines would break the one-event-per-line invariant — flatten them (diagnostic fields only). */
private fun flattenLine(s: String): String = if ('\n' in s || '\r' in s) s.replace('\n', ' ').replace('\r', ' ') else s

// --- TracePath: "-" (unknown) or family:port:hiHex:loHex ---

internal fun encodeTracePath(path: TracePath?): String =
    if (path == null) {
        "-"
    } else {
        "${familyNumber(path.family)}:${path.port}:${path.hi.toULong().toString(16)}:${path.lo.toULong().toString(16)}"
    }

internal fun decodeTracePath(s: String): TracePath? {
    if (s == "-") return null
    val p = s.split(':')
    require(p.size == 4) { "malformed TracePath '$s'" }
    val family =
        when (p[0]) {
            "4" -> IpFamily.V4
            "6" -> IpFamily.V6
            else -> throw TracePathFamilyMalformed(p[0], s)
        }
    return TracePath(family, p[1].toInt(), p[2].toULong(16).toLong(), p[3].toULong(16).toLong())
}

private fun familyNumber(family: IpFamily): Int =
    when (family) {
        IpFamily.V4 -> 4
        IpFamily.V6 -> 6
    }

// --- TracedNetworkState: Unknown | Offline | LinkLocal <id> | Routable <id> <internet> ---
// <internet> := Confirmed | Pending | Limited | Unobserved | Blocked:CaptivePortal | Blocked:Suspended
// The rung name comes first so a trace is greppable by rung, and only the rungs that carry a link
// spend fields on identity — an Offline line is three tokens, exactly as it was.

internal fun encodeNetworkState(state: TracedNetworkState): String =
    when (state) {
        TracedNetworkState.Unknown -> "Unknown"
        TracedNetworkState.Offline -> "Offline"
        is TracedNetworkState.LinkLocal -> "LinkLocal ${encodeNetworkId(state.id)}"
        is TracedNetworkState.Routable -> "Routable ${encodeNetworkId(state.id)} ${encodeInternetAccess(state.internet)}"
    }

internal fun decodeNetworkState(s: String): TracedNetworkState {
    val f = s.split(' ')
    return when (f[0]) {
        "Unknown" -> TracedNetworkState.Unknown
        "Offline" -> TracedNetworkState.Offline
        "LinkLocal" -> {
            require(f.size == 2) { "LinkLocal expects 1 field (id), got ${f.size - 1}: '$s'" }
            TracedNetworkState.LinkLocal(decodeNetworkId(f[1]))
        }
        "Routable" -> {
            require(f.size == 3) { "Routable expects 2 fields (id, internet), got ${f.size - 1}: '$s'" }
            TracedNetworkState.Routable(decodeNetworkId(f[1]), decodeInternetAccess(f[2]))
        }
        else -> throw IllegalArgumentException("malformed TracedNetworkState '$s'")
    }
}

internal fun encodeInternetAccess(access: TracedInternetAccess): String =
    when (access) {
        TracedInternetAccess.Unobserved -> "Unobserved"
        TracedInternetAccess.Observed.Confirmed -> "Confirmed"
        TracedInternetAccess.Observed.Pending -> "Pending"
        TracedInternetAccess.Observed.Limited -> "Limited"
        is TracedInternetAccess.Observed.Blocked ->
            when (access.reason) {
                TracedBlockReason.CaptivePortal -> "Blocked:CaptivePortal"
                TracedBlockReason.Suspended -> "Blocked:Suspended"
            }
    }

internal fun decodeInternetAccess(s: String): TracedInternetAccess =
    when (s) {
        "Unobserved" -> TracedInternetAccess.Unobserved
        "Confirmed" -> TracedInternetAccess.Observed.Confirmed
        "Pending" -> TracedInternetAccess.Observed.Pending
        "Limited" -> TracedInternetAccess.Observed.Limited
        "Blocked:CaptivePortal" -> TracedInternetAccess.Observed.Blocked(TracedBlockReason.CaptivePortal)
        "Blocked:Suspended" -> TracedInternetAccess.Observed.Blocked(TracedBlockReason.Suspended)
        else -> throw IllegalArgumentException("malformed TracedInternetAccess '$s'")
    }

// --- TracedCapability: <mechanism> <resolution> ---
// <mechanism>  := PlatformSignalled | Static | Unknown | Polled(<nanos>)
// <resolution> := RouteAndInternet | RouteOnly | LinkOnly | Asserted

internal fun encodeMechanism(mechanism: TracedMechanism): String =
    when (mechanism) {
        TracedMechanism.PlatformSignalled -> "PlatformSignalled"
        TracedMechanism.Static -> "Static"
        TracedMechanism.Unknown -> "Unknown"
        is TracedMechanism.Polled -> "Polled(${mechanism.interval.inWholeNanoseconds})"
    }

private fun decodeMechanism(s: String): TracedMechanism =
    when {
        s == "PlatformSignalled" -> TracedMechanism.PlatformSignalled
        s == "Static" -> TracedMechanism.Static
        s == "Unknown" -> TracedMechanism.Unknown
        s.startsWith("Polled(") && s.endsWith(")") ->
            TracedMechanism.Polled(s.substring(7, s.length - 1).toLong().nanoseconds)
        else -> throw IllegalArgumentException("malformed TracedMechanism '$s'")
    }

internal fun encodeResolution(resolution: TracedResolution): String =
    when (resolution) {
        TracedResolution.RouteAndInternet -> "RouteAndInternet"
        TracedResolution.RouteOnly -> "RouteOnly"
        TracedResolution.LinkOnly -> "LinkOnly"
        TracedResolution.Asserted -> "Asserted"
    }

private fun decodeResolution(s: String): TracedResolution =
    when (s) {
        "RouteAndInternet" -> TracedResolution.RouteAndInternet
        "RouteOnly" -> TracedResolution.RouteOnly
        "LinkOnly" -> TracedResolution.LinkOnly
        "Asserted" -> TracedResolution.Asserted
        else -> throw IllegalArgumentException("malformed TracedResolution '$s'")
    }

// --- TracedNetworkId: Unidentified | KindOnly:<kind> | Link:<kind>:<handle> ---
// <kind> := Wifi | Cellular | Ethernet | Vpn(<kind>,<kind>,...) | Other(<escaped>)
// <kind> never contains ':' or ' ' (Other's raw label is %-escaped), so Link splits on the LAST ':'.

internal fun encodeNetworkId(id: TracedNetworkId): String =
    when (id) {
        is TracedNetworkId.Unidentified -> "Unidentified"
        is TracedNetworkId.KindOnly -> "KindOnly:${encodeKind(id.kind)}"
        is TracedNetworkId.Link -> "Link:${encodeKind(id.kind)}:${id.handle}"
    }

internal fun decodeNetworkId(s: String): TracedNetworkId =
    when {
        s == "Unidentified" -> TracedNetworkId.Unidentified
        s.startsWith("KindOnly:") -> TracedNetworkId.KindOnly(decodeKind(s.removePrefix("KindOnly:")))
        s.startsWith("Link:") -> {
            val body = s.removePrefix("Link:")
            val sep = body.lastIndexOf(':')
            require(sep > 0) { "malformed TracedNetworkId '$s'" }
            TracedNetworkId.Link(decodeKind(body.substring(0, sep)), body.substring(sep + 1).toLong())
        }
        else -> throw IllegalArgumentException("malformed TracedNetworkId '$s'")
    }

private fun encodeKind(kind: TracedNetworkKind): String =
    when (kind) {
        TracedNetworkKind.Wifi -> "Wifi"
        TracedNetworkKind.Cellular -> "Cellular"
        TracedNetworkKind.Ethernet -> "Ethernet"
        is TracedNetworkKind.Vpn -> "Vpn(${kind.transports.joinToString(",") { encodeKind(it) }})"
        is TracedNetworkKind.Other -> "Other(${escapeLabel(kind.raw)})"
    }

private fun decodeKind(s: String): TracedNetworkKind =
    when {
        s == "Wifi" -> TracedNetworkKind.Wifi
        s == "Cellular" -> TracedNetworkKind.Cellular
        s == "Ethernet" -> TracedNetworkKind.Ethernet
        s.startsWith("Vpn(") && s.endsWith(")") -> {
            val inner = s.substring(4, s.length - 1)
            if (inner.isEmpty()) {
                TracedNetworkKind.Vpn(emptySet())
            } else {
                TracedNetworkKind.Vpn(splitTopLevel(inner).map { decodeKind(it) }.toSet())
            }
        }
        s.startsWith("Other(") && s.endsWith(")") ->
            TracedNetworkKind.Other(unescapeLabel(s.substring(6, s.length - 1)))
        else -> throw IllegalArgumentException("malformed TracedNetworkKind '$s'")
    }

/** Split on commas that are not nested inside `Vpn(...)` parentheses. */
private fun splitTopLevel(s: String): List<String> {
    val out = mutableListOf<String>()
    var depth = 0
    var start = 0
    for (i in s.indices) {
        when (s[i]) {
            '(' -> depth++
            ')' -> depth--
            ',' ->
                if (depth == 0) {
                    out += s.substring(start, i)
                    start = i + 1
                }
        }
    }
    out += s.substring(start)
    return out
}

// Minimal %-escape for every free-form platform label in the grammar — TracedNetworkKind.Other's, the
// cellular bearer's, and an OS_NET link name — so a raw label can never contain a delimiter of any
// of them: ' ', ':', '(', ')', ',', '|', ';', '='.
// Char-level (no ByteArray): non-delimiter characters, including non-ASCII, pass through unchanged.

internal fun escapeLabel(raw: String): String =
    buildString(raw.length) {
        for (c in raw) {
            when (c) {
                '%' -> append("%25")
                ' ' -> append("%20")
                ':' -> append("%3A")
                '(' -> append("%28")
                ')' -> append("%29")
                ',' -> append("%2C")
                '|' -> append("%7C")
                ';' -> append("%3B")
                '=' -> append("%3D")
                '\n' -> append("%0A")
                '\r' -> append("%0D")
                else -> append(c)
            }
        }
    }

internal fun unescapeLabel(escaped: String): String =
    buildString(escaped.length) {
        var i = 0
        while (i < escaped.length) {
            val c = escaped[i]
            if (c == '%' && i + 3 <= escaped.length) {
                append(escaped.substring(i + 1, i + 3).toInt(16).toChar())
                i += 3
            } else {
                append(c)
                i++
            }
        }
    }
