package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.PacketNumber
import com.ditchoom.quic.quiche.QuicRole
import kotlin.math.abs

/** Where an end skipped a packet number, as the lengths of the other end's acknowledgements tell. */
internal sealed interface SkipPlace {
    /** The number skipped just before the end's datagram [before], and before no other. */
    data class Known(
        val before: Int,
    ) : SkipPlace

    /** Before one of [candidates]: the recorded lengths are the same for each. The replay skips before the last. */
    data class OneOf(
        val candidates: List<Int>,
    ) : SkipPlace
}

/** How far the lengths of a replay agree with the recorded ones, to a byte: an acknowledgement's delay is not recorded. */
internal sealed interface LengthsAgree {
    data object Throughout : LengthsAgree

    /** Until [role]'s datagram [ordinal], [length] bytes long where [recorded] were recorded; no place of a skip explains it. */
    data class Until(
        val role: QuicRole,
        val ordinal: Int,
        val length: Int,
        val recorded: Int,
    ) : LengthsAgree
}

/** The skips read back from a recording that does not hold them, with the replay they give. */
internal class SkipsReadBack(
    val client: List<SkipPlace>,
    val server: List<SkipPlace>,
    val agree: LengthsAgree,
    val report: RunReplayReport,
)

/**
 * The packet numbers the ends of [run] skipped, for a recording from before they were recorded. A skipped number is one more
 * range in the other end's acknowledgements, two bytes of the datagram that holds it: at the first datagram of another length, each
 * datagram its end had just read is tried as the one after a skip, and the one that carries the agreement furthest is kept. A
 * skip beside a lost packet makes no range of its own and is not found, and one read together with others is found among them.
 */
internal suspend fun readBackSkips(
    env: () -> MigrationSimEnv,
    run: RecordedRun,
): SkipsReadBack {
    val found = mapOf(QuicRole.Client to sortedMapOf<Int, SkipPlace>(), QuicRole.Server to sortedMapOf<Int, SkipPlace>())

    suspend fun tried(
        role: QuicRole,
        before: Int,
    ) = agreement(
        replayRecording(
            env(),
            run.skipping(
                found.getValue(QuicRole.Client).keys + setOfNotNull(before.takeIf { role == QuicRole.Client }),
                found.getValue(QuicRole.Server).keys + setOfNotNull(before.takeIf { role == QuicRole.Server }),
            ),
        ),
    )

    var now = agreement(replayRecording(env(), run.skipping(emptySet(), emptySet())))
    while (true) {
        val off = now.off ?: break
        val skipper = if (off.role == QuicRole.Client) QuicRole.Server else QuicRole.Client
        val reader = if (off.role == QuicRole.Client) run.client else run.server
        val tries =
            reader
                .readBefore(off.write.ordinal)
                .filter { it !in found.getValue(skipper) }
                .map { it to tried(skipper, it) }
        val best = tries.maxWithOrNull(compareBy({ it.second.reached }, { -it.second.byAByte }))?.second ?: break
        if (best.reached <= now.reached) break
        val places = tries.filter { it.second.reached == best.reached && it.second.byAByte == best.byAByte }.map { it.first }
        found.getValue(skipper)[places.last()] = if (places.size == 1) SkipPlace.Known(places.single()) else SkipPlace.OneOf(places)
        now = agreement(replayRecording(env(), run.skipping(found.getValue(QuicRole.Client).keys, found.getValue(QuicRole.Server).keys)))
    }
    return SkipsReadBack(
        found.getValue(QuicRole.Client).values.toList(),
        found.getValue(QuicRole.Server).values.toList(),
        now.off?.let { LengthsAgree.Until(it.role, it.write.ordinal, it.write.length, it.write.recordedLength) } ?: LengthsAgree.Throughout,
        now.report,
    )
}

/** The first datagram of [role] whose length is not the recorded one. */
private class Off(
    val role: QuicRole,
    val write: ReplayedWrite,
)

private class Agreement(
    val report: RunReplayReport,
    val off: Off?,
    /** How many datagrams of both ends came before [off]. */
    val reached: Int,
    /** How many of them are a byte longer or shorter than recorded. */
    val byAByte: Int,
)

private fun agreement(report: RunReplayReport): Agreement {
    val off =
        listOf(report.client, report.server)
            .flatMap { end ->
                end.wrote
                    .filter { it.ordinal >= FLIGHTS && abs(it.length - it.recordedLength) > 1 }
                    .take(1)
                    .map { Off(end.role, it) }
            }.minByOrNull { it.write.place }
    val all = report.client.wrote + report.server.wrote
    val reached = off?.write?.place ?: all.size
    return Agreement(report, off, reached, all.count { it.place < reached && it.length != it.recordedLength })
}

/** The other end's datagrams the end had read last when it wrote its [ordinal]. */
private fun RecordedEnd.readBefore(ordinal: Int): List<Int> =
    actions
        .take(actions.indexOfFirst { it is EndAction.Wrote && it.ordinal == ordinal })
        .filterIsInstance<EndAction.Read>()
        .mapNotNull { (it.from as? Origin.Wrote)?.ordinal }
        .takeLast(REACH)

/** This run with quiche told to skip a number before those datagrams of its ends, and before no other. */
internal fun RecordedRun.skipping(
    client: Set<Int>,
    server: Set<Int>,
) = RecordedRun(name, alpn, this.client.skipping(client), this.server.skipping(server), opening, clientInitial, serverFlight)

private fun RecordedEnd.skipping(before: Set<Int>) =
    RecordedEnd(
        role,
        transport,
        actions.map {
            when (it) {
                is EndAction.Wrote -> it.copy(number = if (it.ordinal in before) PacketNumber.Skipped else PacketNumber.Kept)
                is EndAction.Drained -> it.copy(number = PacketNumber.Kept)
                else -> it
            }
        },
        end,
        reads,
        dryPasses,
    )

/** How many of the last datagrams read are tried as the one after a skip. */
private const val REACH = 12

/** The datagrams of an end's first flight, whose length its certificate decides. */
private const val FLIGHTS = 4
