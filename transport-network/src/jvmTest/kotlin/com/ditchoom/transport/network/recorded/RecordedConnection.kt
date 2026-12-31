@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network.recorded

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.network.CarryingEnd
import com.ditchoom.transport.network.Happened
import com.ditchoom.transport.network.NewEnd
import com.ditchoom.transport.network.PathAnswers
import com.ditchoom.transport.network.Route
import com.ditchoom.transport.network.RouteFact
import com.ditchoom.transport.network.Seat
import com.ditchoom.transport.network.Sight
import java.io.File
import kotlin.math.abs

/** What stands in the trace of one connection and matters to its choice of routes; times in nanoseconds of the recorder. */
internal class TraceLines(
    files: List<File>,
) {
    class Mark(
        val at: Long,
        val name: String,
    )

    /** A socket whose path was probed, on a network of [kind] as its first round trip was assumed. */
    class Probed(
        val at: Long,
        val path: Int,
        val kind: NetworkKind?,
    )

    /** Times, of which there may be millions. */
    class Longs {
        var values = LongArray(1024)
        var size = 0

        fun add(value: Long) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = value
        }

        fun sorted(): LongArray = values.copyOf(size).also { it.sort() }
    }

    val marks = ArrayList<Mark>()
    val probed = ArrayList<Probed>()
    val migrated = ArrayList<Probed>()
    val arrivedOn = ArrayList<Probed>()
    val osNet = ArrayList<Pair<Long, String>>()
    val came = Longs()

    /** When data of the application left. */
    val written = Longs()
    private var unsent = false
    var family = '?'
    var established = -1L
    var last = 0L

    init {
        for (file in files) file.eachLine(::take)
        marks.sortBy { it.at }
        probed.sortBy { it.at }
        migrated.sortBy { it.at }
        arrivedOn.sortBy { it.at }
        osNet.sortBy { it.first }
    }

    private fun take(line: String) {
        if (!line.startsWith("v1 ")) return
        val timeEnd = line.indexOf(' ', 3)
        if (timeEnd < 0) return
        val at = line.substring(3, timeEnd).toLongOrNull() ?: return
        val kindEnd = line.indexOf(' ', timeEnd + 1).let { if (it < 0) line.length else it }
        when (line.substring(timeEnd + 1, kindEnd)) {
            "OS_NET" -> {
                osNet += at to line.substring(kindEnd + 1)
                return
            }
            "DGRAM_IN" -> came.add(at)
            "DGRAM_OUT" -> {
                if (unsent) written.add(at)
                unsent = false
                if (family == '?') {
                    family = line
                        .substring(kindEnd + 1)
                        .split(' ', limit = 3)
                        .getOrNull(1)
                        ?.firstOrNull() ?: '?'
                }
            }
            // Its own time is that of the turn before: what was written leaves with the next datagram.
            "STREAM_WRITE" -> unsent = unsent || line.substring(kindEnd + 1).split(' ', limit = 3).getOrNull(1) != "0"
            "PATH_STATE" -> marks += Mark(at, line.substring(kindEnd + 1).substringBefore(' '))
            "STATE" -> if (established < 0 && ".Established" in line) established = at
            "CALL" -> called(at, line.substring(kindEnd + 1).split(' '))
        }
        // A phone's clock of years: not the recorder's.
        if (at < LONGEST) last = maxOf(last, at)
    }

    private fun called(
        at: Long,
        part: List<String>,
    ) {
        when (part[0]) {
            "PathProbed" -> probed += Probed(at, part[1].toInt(), PRIORS[part[2].toLong()])
            "PathMigrated" -> migrated += Probed(at, part[1].toInt(), null)
            "ArrivedOn" -> arrivedOn += Probed(at, part[1].toInt(), null)
        }
    }

    private companion object {
        const val LONGEST = 100_000_000_000_000_000L

        /** The round trip a path is assumed to have before it is known, by the kind of its network (`HandshakeRule.priorOf`). */
        val PRIORS =
            mapOf(
                40_000_000L to NetworkKind.Ethernet,
                80_000_000L to NetworkKind.Wifi,
                150_000_000L to NetworkKind.Cellular,
            )
    }
}

/** What was read, and what had to be assumed for it. */
internal class Tally {
    val counts = java.util.TreeMap<String, Int>()

    fun add(
        what: String,
        by: Int = 1,
    ) {
        counts.merge(what, by, Int::plus)
    }

    fun add(other: Tally) = other.counts.forEach { (what, by) -> add(what, by) }
}

/** One recorded connection as the facts its deciders are told. */
internal class RecordedConnection(
    val device: String,
    val build: String,
    val facts: List<RouteFact>,
    val until: Nanos,
    /** When the recorded build asked for a socket elsewhere. */
    val moved: List<Nanos>,
    val tally: Tally,
)

/** Whether a late answer, which no recording names, is worked out from the times of the datagrams. */
internal enum class LateAnswers { WorkedOut, LeftOut }

/**
 * Turns [trace] and the device's [log] into facts.
 *
 * Read as recorded: the platform's network, its state and its addresses; which socket carries, from when, and the kind of its network; when
 * the path was called silent and when it answered again; when something came in.
 *
 * Worked out from these: which of two networks of a kind it is (the one the device was on then); where the platform's route leads (whether the
 * address that carries is one of the platform's network's); what is not heard on a new path yet (nothing came in on it).
 *
 * Assumed, and counted in [tally]: that another radio's network the device has up may be used, from the moment an answer is late or the
 * path silent until it answers; when an answer is late ([LateAnswers]), as the round trip is not in the trace; the shift between the clocks of the trace
 * and the device, found from the changes both saw.
 */
internal class FactsOf(
    private val trace: TraceLines,
    private val log: DeviceLog,
    /** The device's time as the trace began, before the shift. */
    begun: Double,
    private val latest: Double,
    private val late: LateAnswers,
) {
    val tally = Tally()
    private val shift = shiftFrom(begun)
    private val begin = begun + shift
    private val facts = ArrayList<RouteFact>()

    private class Event(
        val at: Long,
        val order: Int,
        val act: () -> Unit,
    )

    private var now = 0L
    private var moment: DeviceMoment? = null
    private var carrier = CarryingEnd(0, NetworkId.Unidentified, Seat.Platform)
    private var carrierAddresses: Set<String> = emptySet()
    private var carrierPath = 0
    private var arrivals = 0
    private var answers: PathAnswers = PathAnswers.InTime
    private var stops = 0L
    private var claimed = false

    private fun toDevice(at: Long): Double = begin + at / 1e6

    private fun toTrace(at: Double): Long = ((at - begin) * 1e6).toLong()

    /** The changes of network both saw name the shift: half of what they say is on either side of it. */
    private fun shiftFrom(begun: Double): Double {
        val shifts = ArrayList<Double>()
        for (mark in trace.marks) {
            if (mark.name != "Gone") continue
            val at = begun + mark.at / 1e6
            var index = log.indexAt(at - BEFORE)
            while (++index < log.moments.size && log.moments[index].at <= at + latest) {
                if (log.moments[index].system !is NetworkState.Offline) continue
                shifts += log.moments[index].at - at
                break
            }
        }
        if (shifts.isEmpty()) {
            tally.add("clocks: no change both saw, up to ${latest.toInt()} ms apart")
            return 0.0
        }
        shifts.sort()
        tally.add("clocks: shift found")
        return shifts[shifts.size / 2]
    }

    /** The facts from the end of the handshake on. */
    fun read(): List<RouteFact> {
        val events = ArrayList<Event>()
        val start = trace.established
        val firstMoment = log.indexAt(toDevice(start))
        moment = log.moments.getOrNull(firstMoment)
        now = start
        carrier = CarryingEnd(0, moment?.system?.networkId ?: NetworkId.Unidentified, Seat.Platform)
        carrierAddresses = moment?.default?.of(trace.family).orEmpty()
        emit(Happened.Looked)
        var index = firstMoment
        while (++index < log.moments.size) {
            val next = log.moments[index]
            val at = toTrace(next.at)
            if (at > trace.last) break
            events += Event(at, 0) { named(next) }
        }
        var landings = 0
        for (mark in trace.marks) {
            if (mark.at < start) continue
            when (mark.name) {
                "Silent" -> events += Event(mark.at, 3) { silent() }
                "Answering" -> events += Event(mark.at, 3) { if (answers !is PathAnswers.InTime) answered() }
                "Gone" -> events += Event(mark.at, 1) { gone(mark.at) }
                "Usable" -> events += Event(mark.at, 1) { usable() }
                "News" -> events += Event(mark.at, 1) { news(mark.at) }
                "Rehomed" -> events += Event(mark.at, 1) { rehomed() }
                "Migrated" -> {
                    val landed = trace.migrated.getOrNull(landings++)
                    events += Event(mark.at, 2) { landed(mark.at, landed) }
                }
            }
        }
        for (on in trace.arrivedOn) events += Event(on.at, 2) { arrivals = on.path }
        val came = trace.came.sorted()
        // Only the first that comes after another end carries, or after a late answer, says anything: found where it is needed.
        firstsAfter(came, events)
        events.sortWith(compareBy({ it.at }, { it.order }))
        for (event in events) {
            if (event.at < start) continue
            now = event.at
            event.act()
        }
        return facts
    }

    /** The arrivals that end a wait, and the answers that were late. */
    private fun firstsAfter(
        came: LongArray,
        events: ArrayList<Event>,
    ) {
        val marks = trace.marks.filter { it.name == "Migrated" }
        for (mark in marks) {
            // Datagrams of the old path may come first: some are looked at, the first on the new path counts.
            var at = came.firstAfter(mark.at)
            var looked = 0
            while (at < came.size && looked++ < LOOKS) {
                events += Event(came[at], 4) { if (answers is PathAnswers.Unsettled && arrivals == carrierPath) answered() }
                at++
            }
        }
        if (late == LateAnswers.LeftOut) return
        val written = trace.written.sorted()
        var roundTrip = 0.0
        var write = 0
        for (c in came.indices) {
            val from = if (c == 0) 0L else came[c - 1]
            while (write < written.size && written[write] <= from) write++
            if (write == written.size || written[write] >= came[c]) continue
            lateAfter(written[write], came[c], roundTrip, events)
            // Only what waits for an answer says how long one takes; the time after a stop is the stop's.
            val sample = (came[c] - written[write]).toDouble()
            if (sample < LONGEST_ROUND_TRIP) roundTrip = if (roundTrip == 0.0) sample else roundTrip * 7 / 8 + sample / 8
        }
        val end = came.lastOrNull() ?: return
        while (write < written.size && written[write] <= end) write++
        if (write < written.size) lateAfter(written[write], Long.MAX_VALUE, roundTrip, events)
    }

    /** Data handed over at [asked] had its answer at [came]: late from the time `SilenceThreshold.late` says, by a round trip seen in the trace. */
    private fun lateAfter(
        asked: Long,
        came: Long,
        roundTrip: Double,
        events: ArrayList<Event>,
    ) {
        if (roundTrip == 0.0) return
        val due = asked + maxOf(LATE_FLOOR, (roundTrip * 9).toLong() + 75 * MILLI)
        if (due >= came || due > trace.last) return
        events += Event(due, 5) { late() }
        if (came != Long.MAX_VALUE) events += Event(came, 4) { if (answers is PathAnswers.Late) answered() }
    }

    private fun LongArray.firstAfter(at: Long): Int {
        val found = binarySearch(at)
        return if (found >= 0) found + 1 else -found - 1
    }

    private fun named(next: DeviceMoment) {
        val was = moment
        moment = next
        // Beside the platform's network its addresses alone are no reason to ask for the route: they flap on their own (QUIC's network feed).
        val asks = carrier.seat == Seat.Platform && was?.default.addresses() != next.default.addresses()
        if (was == null || was.system != next.system || asks) {
            tally.add(
                if (was?.system?.networkId !=
                    next.system.networkId
                ) {
                    "platform names another network"
                } else {
                    "platform names the same network anew"
                },
            )
            emit(Happened.Named(route()))
        } else if (was.others.map { it.id } != next.others.map { it.id }) {
            tally.add("another network came or went beside")
            emit(Happened.Looked)
        } else {
            tally.add("platform says the same again")
            emit(Happened.Said)
        }
    }

    private fun Attached?.addresses(): Set<String> = this?.of(trace.family).orEmpty()

    private fun route(): Route {
        val seen = moment ?: return Route.None
        if (seen.system !is NetworkState.Up) return Route.None
        val here = seen.default.addresses()
        return when {
            here.isEmpty() -> Route.None
            carrierAddresses.none { it in here } -> Route.Elsewhere
            carrier.seat == Seat.Platform && seen.system.networkId != carrier.on -> Route.SameAddressElsewhere
            else -> Route.Here
        }
    }

    /** The connection was told that there is no network. The device's log may have no line of it: it is one all the same. */
    private fun gone(at: Long) {
        val near = toDevice(at)
        val seen = moment ?: return
        if (seen.system !is NetworkState.Up || route() == Route.None) return
        val index = log.indexAt(near + NEAR)
        val nearby = (maxOf(0, log.indexAt(near - NEAR))..index).map { log.moments[it] }
        if (nearby.any { it.system is NetworkState.Offline }) return
        tally.add("no network, said by the connection alone")
        named(DeviceMoment(near, NetworkState.Offline, null, seen.others))
    }

    /** After [gone] without a line of the device's, the network is back as the device last named it. */
    private fun usable() {
        val seen = moment ?: return
        if (seen.system !is NetworkState.Offline) return
        val index = log.indexAt(toDevice(now) + NEAR)
        val real = log.moments.getOrNull(index) ?: return
        if (real.system is NetworkState.Up && real !== seen) named(DeviceMoment(toDevice(now), real.system, real.default, real.others))
    }

    /** The recorded build asked a question for something the platform said: if the device's log has no line then, its line is missing. */
    private fun news(at: Long) {
        val near = toDevice(at)
        val index = log.indexAt(near + NEAR_WORD)
        if (index >= 0 && abs(log.moments[index].at - near) <= NEAR_WORD) return
        tally.add("a word of the platform, known only by the question it led to")
        emit(Happened.Said)
    }

    private fun rehomed() {
        val seen = moment ?: return
        carrier = CarryingEnd(carrier.end, seen.system.networkId, carrier.seat)
        carrierAddresses = seen.default.addresses().ifEmpty { carrierAddresses }
        tally.add("the socket took its network's new name")
        emit(Happened.Looked)
    }

    private fun landed(
        at: Long,
        landing: TraceLines.Probed?,
    ) {
        val asked = trace.probed.lastOrNull { it.path == landing?.path && it.at <= landing.at }
        // Where the platform led as the socket was asked for, or just after: the device's line and the trace's are not one.
        val then = log.moments.getOrNull(log.indexAt(toDevice(asked?.at ?: at) + SAME_TIME)) ?: moment
        val kind = asked?.kind
        val platforms = kind == null || then?.system?.networkId.kind() == kind
        val on =
            if (platforms) {
                then?.default ?: moment?.default
            } else {
                then?.others?.firstOrNull { it.id.kind() == kind } ?: moment?.others?.firstOrNull { it.id.kind() == kind }
            }
        if (kind == null) tally.add("landed on a network of no recorded kind: taken as the platform's")
        if (on == null) tally.add("landed on a network the device's log does not show")
        tally.add(if (platforms) "landed on the platform's network" else "landed beside the platform's network")
        val id = on?.id ?: kind?.let { NetworkId.KindOnly(it) } ?: NetworkId.Unidentified
        carrier = CarryingEnd(carrier.end + 1, id, if (platforms) Seat.Platform else Seat.Beside)
        carrierAddresses = on.addresses()
        carrierPath = landing?.path ?: arrivals
        if (!platforms) claimed = true
        answers = PathAnswers.Unsettled(stops)
        emit(Happened.Landed(route()))
    }

    private fun NetworkId?.kind(): NetworkKind? =
        when (this) {
            is NetworkId.Link -> kind
            is NetworkId.KindOnly -> kind
            is NetworkId.Unidentified, null -> null
        }

    private fun late() {
        if (answers is PathAnswers.Late || answers is PathAnswers.Silent) return
        answers = PathAnswers.Late(++stops)
        claimed = true
        tally.add("an answer is late")
        emit(Happened.Looked)
    }

    private fun silent() {
        if (answers !is PathAnswers.Late) stops++
        tally.add(if (answers is PathAnswers.Late) "silent after a late answer" else "silent, with no late answer before it")
        answers = PathAnswers.Silent(stops)
        claimed = true
        emit(Happened.Looked)
    }

    private fun answered() {
        answers = PathAnswers.InTime
        tally.add("answers again")
        val had = could()
        val back = claimed && carrier.seat == Seat.Platform
        if (back) claimed = false
        emit(Happened.Looked)
        if (back && had.isNotEmpty()) emit(Happened.GivenBack)
    }

    private fun could(): List<NetworkId> =
        if (claimed) {
            moment?.others.orEmpty().map { it.id }.filter {
                it != carrier.on ||
                    carrier.seat == Seat.Beside
            }
        } else {
            emptyList()
        }

    private fun emit(what: Happened) {
        val system = moment?.system ?: NetworkState.Unknown
        val newEnd = if (system is NetworkState.Up && route() != Route.None) NewEnd.Possible else NewEnd.Impossible
        facts += RouteFact(Nanos(now), Sight(carrier, answers, system, could(), newEnd), what)
    }

    private companion object {
        const val MILLI = 1_000_000L
        const val LATE_FLOOR = 500 * MILLI
        const val LONGEST_ROUND_TRIP = 2_000.0 * MILLI

        /** How far apart, in milliseconds, one change of network may stand in both logs. */
        const val NEAR = 600.0
        const val NEAR_WORD = 150.0
        const val SAME_TIME = 100.0
        const val BEFORE = 50.0
        const val LOOKS = 50
    }
}
