package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp1V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp1V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp2V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp2V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp3V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp3V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp4V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp4V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp5V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp5V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp6V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp6V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp7V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp7V6
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp8V4
import com.ditchoom.quic.quiche.replay.conditions.fixtures.tripEp8V6
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The eight silences a phone's QUIC connections had in a 65 h recording, as scripts: what each connection's own datagrams and the OS said
 * ([fixtures], written from the phone's recordings by [TripFixturesFromRecordings]), and, for the longest, what its other connections showed of the
 * network. Every number is a span of seconds from the start of a script or from the move to cellular: no date, no place, no address, no network name.
 *
 * What the fixtures cannot hold: they are the phone's side only. A datagram the phone sent into a span where it saw no answer is taken as lost,
 * or (for [OutageIs.Held]) as delivered when the next span begins. The server's capture says which it was: in EP4, EP6 and EP7 nearly all, or more
 * than half, of what the phone sent reached the server late and in order, the longest wait over a minute ([OutageIs.Held]); in EP1, EP2, EP3 and EP8
 * about half never came. [serverSaw] has its times for the longest silence; [openings] is the older guess from the phone's fresh connections.
 */
internal class Trip(
    val name: String,
    val lane: String,
    /** The silence the phone recorded, by the recording's own measure (the union of the echoes outstanding for 10 s or more). */
    val recordedDark: Duration,
    val conditions: Conditions,
)

internal object TripScripts {
    private val QUICK_ONE_WAY = 40.milliseconds

    val all: List<Trip> =
        listOf(
            Trip("EP1", "v4", 48.seconds, tripEp1V4),
            Trip("EP1", "v6", 48.seconds, tripEp1V6),
            Trip("EP2", "v4", 21.seconds, tripEp2V4),
            Trip("EP2", "v6", 21.seconds, tripEp2V6),
            Trip("EP3", "v4", 56.seconds, tripEp3V4),
            Trip("EP3", "v6", 83.seconds, tripEp3V6),
            Trip("EP4", "v4", 24.seconds, tripEp4V4),
            Trip("EP4", "v6", 24.seconds, tripEp4V6),
            Trip("EP5", "v4", 14.seconds, tripEp5V4),
            Trip("EP5", "v6", 14.seconds, tripEp5V6),
            Trip("EP6", "v4", 27.seconds, tripEp6V4),
            Trip("EP6", "v6", 27.seconds, tripEp6V6),
            Trip("EP7", "v4", 134.seconds, tripEp7V4),
            Trip("EP7", "v6", 134.seconds, tripEp7V6),
            Trip("EP8", "v4", 23.4.seconds, tripEp8V4),
            Trip("EP8", "v6", 23.0.seconds, tripEp8V6),
        )

    /** A fresh connection of the phone's over the same cellular network got through from [from] to [until], seconds after the move to cellular; it was up [upIn] after it began. */
    class Opening(
        val from: Duration,
        val until: Duration,
        val upIn: Duration,
    )

    /**
     * What the phone's fresh connections showed of the network after the move to cellular in the longest silence: dead at 6 to 12 s and 44 to 50 s and
     * four rounds from 97 to 120 s; up in 0.9 s from about 51 s, up in 5.7 s from about 84 s, up in 4.4 s from about 122 s; the usual Wi-Fi back
     * at 144 s. Where each ends is not known: it is the end of the next round that failed, or of the evidence.
     */
    val openings =
        listOf(
            Opening(51.seconds, 62.seconds, 900.milliseconds),
            Opening(83.5.seconds, 90.seconds, 5_700.milliseconds),
            Opening(121.8.seconds, 144.5.seconds, 4_400.milliseconds),
        )

    /**
     * When datagrams of the two connections, from the carrying socket or one beside it, reached the server in the longest silence, by its own
     * capture, seconds after the move to cellular: moments, each a queue let go, and the server's answers of the same moments reached the phone. The
     * first is one in which only the phone got something.
     */
    val serverSaw =
        listOf(
            27.6 to 27.9,
            32.0 to 32.2,
            35.4 to 36.2,
            43.3 to 43.5,
            49.2 to 52.4,
            54.6 to 55.6,
            58.4 to 59.4,
            89.9 to 90.4,
            128.3 to 144.5,
        ).map { (from, until) -> Opening(from.seconds, until.seconds, QUICK_ONE_WAY * 2) }

    /** How long a datagram takes across the link in an opening. */
    enum class OpeningPace { Quick, AsTheDialWas }

    /**
     * When the phone moved in [conditions]: the first network it was told of that is not the one it began on, or, with no such report (it
     * was on cellular throughout), the start of the first outage.
     */
    fun moveAt(conditions: Conditions): Duration =
        conditions.os
            .filterIsInstance<OsEvent.Up>()
            .firstOrNull { it.up.network != conditions.start.network }
            ?.at
            ?: conditions.link
                .filterIsInstance<LinkWindow.Outage>()
                .firstOrNull()
                ?.from
            ?: Duration.ZERO

    /** [conditions] with the phone's other connections' openings laid over its link, and listed as [Conditions.openings]. */
    fun withOpenings(
        conditions: Conditions,
        pace: OpeningPace,
        openings: List<Opening> = this.openings,
    ): Conditions {
        val move = moveAt(conditions)
        var link = conditions.link
        for (opening in openings) {
            val oneWay = if (pace == OpeningPace.Quick) QUICK_ONE_WAY else maxOf(QUICK_ONE_WAY, opening.upIn / 2)
            link = overlay(link, move + opening.from, move + opening.until, oneWay)
        }
        return conditions.copy(link = link, openings = openings.map { TimeSpan(move + it.from, move + it.until) })
    }

    private fun overlay(
        link: List<LinkWindow>,
        from: Duration,
        until: Duration,
        oneWay: Duration,
    ): List<LinkWindow> {
        val out = ArrayList<LinkWindow>()
        for (window in link) {
            if (window.until <= from || window.from >= until) {
                out += window
                continue
            }
            if (window.from < from) out += cut(window, window.from, from)
            if (window.until > until) out += cut(window, until, window.until)
        }
        out += LinkWindow.Flowing(from, until, DelayRange(oneWay, oneWay), PerMille(0), PerMille(0))
        return out.sortedBy { it.from }
    }

    private fun cut(
        window: LinkWindow,
        from: Duration,
        until: Duration,
    ): LinkWindow =
        when (window) {
            is LinkWindow.Outage -> window.copy(from = from, until = until)
            is LinkWindow.Flowing -> window.copy(from = from, until = until)
        }
}
