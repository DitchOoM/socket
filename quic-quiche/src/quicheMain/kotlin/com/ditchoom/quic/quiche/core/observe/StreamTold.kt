package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.AbortCode
import com.ditchoom.quic.AbortKind
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.DiscardWhy
import com.ditchoom.quic.Doer
import com.ditchoom.quic.OpenWaitEnd
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamDirection
import com.ditchoom.quic.StopSkipped
import com.ditchoom.quic.StopSkippedWhy
import com.ditchoom.quic.StreamAborted
import com.ditchoom.quic.StreamDelivered
import com.ditchoom.quic.StreamDiscarded
import com.ditchoom.quic.StreamEnd
import com.ditchoom.quic.StreamOpenWaitEnd
import com.ditchoom.quic.StreamOpenWaiting
import com.ditchoom.quic.StreamOpened
import com.ditchoom.quic.StreamReadGivenBack
import com.ditchoom.quic.StreamReceived
import com.ditchoom.quic.StreamWritten
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where

// What a connection tells of its streams: each is one flag read when nobody observes, and a stream's bytes are never in a fact.

private fun ConnFacts.at(stream: Long): Where.Stream = Where.Stream(this.at, stream)

/** A stream id's direction: the second bit says unidirectional. */
internal fun directionOf(stream: Long): QuicStreamDirection =
    if (stream and UNI_BIT == 0L) QuicStreamDirection.Bidirectional else QuicStreamDirection.Unidirectional

private const val UNI_BIT = 2L

/** The stream was opened by [by]. */
internal fun ConnFacts.opened(
    stream: Long,
    by: Doer,
) = debug { StreamOpened(at(stream), by, directionOf(stream)) }

/** quiche gave [bytes] of the stream, with the peer's FIN when [fin]. */
internal fun ConnFacts.received(
    stream: Long,
    bytes: Int,
    fin: Boolean,
) = debug { StreamReceived(at(stream), bytes.bytes, streamEnd(fin)) }

/** [bytes] of the stream went to the app, with the peer's FIN when [fin]. */
internal fun ConnFacts.delivered(
    stream: Long,
    bytes: Int,
    fin: Boolean,
) = debug { StreamDelivered(at(stream), bytes.bytes, streamEnd(fin)) }

/** A read of the stream gave back the [had] bytes it was shown, which are fewer than the [needed] it asks again for. */
internal fun ConnFacts.readGivenBack(
    stream: Long,
    had: Int,
    needed: Int,
) = debug { StreamReadGivenBack(at(stream), had.bytes, needed.bytes) }

/** The app offered [offered] bytes and quiche took [taken]; our FIN went with them when [fin]. */
internal fun ConnFacts.written(
    stream: Long,
    offered: Int,
    taken: Int,
    fin: Boolean,
) = debug { StreamWritten(at(stream), offered.bytes, taken.bytes, streamEnd(fin)) }

/** [by] cut the stream with a [kind] and [code], because of [why]. */
internal fun ConnFacts.aborted(
    stream: Long,
    kind: AbortKind,
    by: Doer,
    code: QuicAppErrorCode,
    why: AbortWhy,
) = leveled(why.level) { StreamAborted(at(stream), kind, by, AbortCode.Reported(code), why) }

/** [by] cut the stream with a [kind], and quiche no longer says with which code. */
internal fun ConnFacts.abortedWithoutCode(
    stream: Long,
    kind: AbortKind,
    by: Doer,
    why: AbortWhy,
) = leveled(why.level) { StreamAborted(at(stream), kind, by, AbortCode.Unreported, why) }

/** A stop asked for was not sent. */
internal fun ConnFacts.stopSkipped(
    stream: Long,
    why: StopSkippedWhy,
) = info { StopSkipped(at(stream), why) }

/** What the connection held of the stream went to no reader. */
internal fun ConnFacts.discarded(
    stream: Long,
    bytes: Int,
    fin: Boolean,
    why: DiscardWhy,
) = info { StreamDiscarded(at(stream), bytes.bytes, streamEnd(fin), why) }

/** An open of [stream]'s kind waits for the peer's limit. */
internal fun ConnFacts.openWaits(direction: QuicStreamDirection) = info { StreamOpenWaiting(it, direction) }

/** An open that waited for the peer's limit came out [how]. */
internal fun ConnFacts.openSettled(
    direction: QuicStreamDirection,
    how: OpenWaitEnd,
) = leveled(how.level) { StreamOpenWaitEnd(it, direction, how) }

/** [bytes] of the stream went to the app on a handler lane, with the peer's FIN when [fin]: no pass, that lane is not the loop. */
internal fun ConnFacts.deliveredOnLane(
    stream: Long,
    bytes: Int,
    fin: Boolean,
) {
    if (debug) tellElsewhere(com.ditchoom.sansio.Level.Debug) { StreamDelivered(at(stream), bytes.bytes, streamEnd(fin)) }
}

/** The stream is over and its receiver takes none of the [bytes] it holds, on a handler lane: no pass, that lane is not the loop. */
internal fun ConnFacts.discardedOnLane(
    stream: Long,
    bytes: Int,
) {
    if (info) {
        tellElsewhere(Level.Info) { StreamDiscarded(at(stream), bytes.bytes, StreamEnd.Fin, DiscardWhy.NobodyReads) }
    }
}

/** The FIN flag quiche reports, as the fact tells it. */
private fun streamEnd(fin: Boolean): StreamEnd = if (fin) StreamEnd.Fin else StreamEnd.More
