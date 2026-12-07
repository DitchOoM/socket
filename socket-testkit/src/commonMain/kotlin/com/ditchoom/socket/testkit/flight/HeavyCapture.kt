package com.ditchoom.socket.testkit.flight

import com.ditchoom.socket.testkit.trace.TraceEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The heavy capture a CI lane turns on for the tests its last red left unexplained (`.github/scripts/junit-summary.py`'s
 * capture escalation): the ids in `core.capture.heavy` / `CORE_CAPTURE_HEAVY`, comma separated, as JUnit names them
 * (`pkg.Class.method`, a `[jvm]`-style suffix ignored). Off for every other test, so a normal run pays nothing.
 */
internal sealed interface Capture {
    data object Normal : Capture

    /** [test] is escalated: its datagrams are written for a packet capture and its stall watch fires early. */
    data object Heavy : Capture
}

/** The capture [test] runs with on this lane. */
internal fun captureOf(test: TestName): Capture = captureOf(test, captureHeavyIds())

internal fun captureOf(
    test: TestName,
    ids: String,
): Capture {
    if (ids.isEmpty()) return Capture.Normal
    val method = test.method.substringBefore('[')
    val simple = "${test.testClass.substringAfterLast('.')}.$method"
    for (raw in ids.split(',')) {
        val id = raw.trim().substringBefore('[')
        if (id.isNotEmpty() && (id == simple || id.endsWith(".$simple"))) return Capture.Heavy
    }
    return Capture.Normal
}

/** How soon a heavy test's stall watch writes its evidence while the body still runs. */
internal val HEAVY_STALL: Duration = 20.seconds

/** The lane's escalated test ids, empty when none. */
internal expect fun captureHeavyIds(): String

/**
 * [events]' datagrams as a hex dump `text2pcap -D` reads into a pcap: one `I`/`O` packet per datagram, its UDP payload
 * as bytes, stamped with its time since the recording began; `null` when [events] carried none. Header lines (`#`)
 * name the peer and the command. Only UDP payloads, never keys: a TLS key log stays in the platform's own files.
 */
internal fun packetDumpOf(
    label: String,
    events: List<TraceEvent>,
): String? {
    val out = StringBuilder()
    var peerPort = 0
    var packets = 0
    for (event in events) {
        val (direction, at, path, hex) =
            when (event) {
                is TraceEvent.DgramIn -> Packet("I", event.at, event.path?.port, event.payloadHex)
                is TraceEvent.DgramOut -> Packet("O", event.at, event.path?.port, event.payloadHex)
                else -> continue
            }
        if (peerPort == 0 && path != null) peerPort = path
        out
            .append(direction)
            .append(' ')
            .append(clockOf(at))
            .append('\n')
        var offset = 0
        while (offset * 2 < hex.length) {
            out.append(offset.toString(16).padStart(6, '0'))
            val end = minOf(hex.length, (offset + BYTES_PER_LINE) * 2)
            var i = offset * 2
            while (i + 1 < end) {
                out.append(' ').append(hex, i, i + 2)
                i += 2
            }
            out.append('\n')
            offset += BYTES_PER_LINE
        }
        out.append('\n')
        packets++
    }
    if (packets == 0) return null
    return "# $label: $packets datagram(s), UDP payloads only (heavy capture); the peer's port is $peerPort.\n" +
        "# text2pcap -D -t '%H:%M:%S.' -u 50000,$peerPort <this file> $label.pcap, then decode the port as QUIC.\n" +
        out.toString()
}

private data class Packet(
    val direction: String,
    val at: Duration,
    val port: Int?,
    val hex: String,
)

private fun clockOf(at: Duration): String {
    val micros = at.inWholeMicroseconds
    val seconds = micros / 1_000_000
    return "${(seconds / 3600).toString().padStart(2, '0')}:${(seconds / 60 % 60).toString().padStart(2, '0')}:" +
        "${(seconds % 60).toString().padStart(2, '0')}.${(micros % 1_000_000).toString().padStart(6, '0')}"
}

private const val BYTES_PER_LINE = 16
