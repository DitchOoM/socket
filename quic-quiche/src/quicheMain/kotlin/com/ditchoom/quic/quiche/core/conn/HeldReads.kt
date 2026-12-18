@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How the peer's side of a held stream stood at the end: still open, finished by its FIN, or reset with a code. */
internal sealed interface HeldEnd {
    data object Open : HeldEnd

    data object Finished : HeldEnd

    class Reset(
        val code: QuicAppErrorCode,
    ) : HeldEnd
}

/** What a read after the end takes for its stream. */
internal sealed interface HeldTake {
    /** Received bytes no read had returned; the caller's from here on. */
    class Bytes(
        val buffer: PlatformBuffer,
    ) : HeldTake

    /** The peer's FIN, or a stream that was already spent at the end. */
    data object Finished : HeldTake

    /** The peer reset the stream with [code]. */
    class Reset(
        val code: QuicAppErrorCode,
    ) : HeldTake

    /** Nothing more: the stream was open at the end and its peer had not finished it, so the read meets the close. */
    data object Closed : HeldTake
}

/** What a read gave back of the bytes it took: nothing, the rest of them, or nothing ever again once the stream was freed. */
private sealed interface HeldFront {
    data object None : HeldFront

    data object Freed : HeldFront

    class Bytes(
        val buffer: PlatformBuffer,
    ) : HeldFront
}

/** Whether a stream still owes its reader something after the end. */
internal enum class Owed { Yes, No }

/**
 * What one stream had received and no read had returned when its connection ended, read out of quiche at the end so the
 * reads after it get it (RFC 9000 §10.2 ends the connection, not what it delivered). Each chunk and the terminal go to
 * one read: [next] moves past them by compare-and-set. What a read left of the bytes it took comes [back] and is the
 * next piece taken, by one read.
 */
@Queue
internal class HeldStream(
    private val chunks: List<PlatformBuffer>,
    private val end: HeldEnd,
) {
    /** The next chunk's index; [chunks].size once only the terminal is left, one past it once a read took that. */
    private val next = AtomicInt(0)
    private val front = AtomicReference<HeldFront>(HeldFront.None)

    fun take(): HeldTake {
        while (true) {
            when (val first = front.load()) {
                is HeldFront.Bytes -> {
                    if (front.compareAndSet(first, HeldFront.None)) return HeldTake.Bytes(first.buffer)
                    continue
                }
                is HeldFront.None, is HeldFront.Freed -> Unit
            }
            val at = next.load()
            if (at < chunks.size) {
                if (next.compareAndSet(at, at + 1)) return HeldTake.Bytes(chunks[at])
                continue
            }
            if (at == chunks.size) next.compareAndSet(at, at + 1)
            return when (end) {
                is HeldEnd.Open -> HeldTake.Closed
                is HeldEnd.Finished -> HeldTake.Finished
                is HeldEnd.Reset -> HeldTake.Reset(end.code)
            }
        }
    }

    /** Whether a read is still owed bytes, a FIN or a reset; an open stream with no bytes left owes only the close. */
    fun owed(): Owed {
        if (front.load() is HeldFront.Bytes) return Owed.Yes
        val at = next.load()
        return when {
            at < chunks.size -> Owed.Yes
            at > chunks.size || end is HeldEnd.Open -> Owed.No
            else -> Owed.Yes
        }
    }

    /** How many bytes the chunks no read took hold, read once the connection ended. */
    fun remaining(): Long {
        var total = 0L
        for (index in next.load().coerceAtLeast(0) until chunks.size) total += chunks[index].remaining()
        return total
    }

    /** The caller let the stream go: the chunks no read took are freed, and what comes [back] after is too. */
    fun free() {
        when (val first = front.exchange(HeldFront.Freed)) {
            is HeldFront.Bytes -> first.buffer.freeIfNeeded()
            is HeldFront.None, is HeldFront.Freed -> Unit
        }
        val from = next.exchange(chunks.size + 1)
        for (index in from until chunks.size) chunks[index].freeIfNeeded()
    }

    /** A read left [rest] of the bytes it took: the next read takes them first. Freed when the stream was let go. */
    fun back(rest: PlatformBuffer) {
        if (!front.compareAndSet(HeldFront.None, HeldFront.Bytes(rest))) rest.freeIfNeeded()
    }
}

/**
 * What a connection held for its readers when it ended, by stream, and what a read of each stream still [live] then
 * takes when nothing was held for it: the close for a receiving side still open, else the end that side already had,
 * its FIN or its reset, as before the end. A stream already spent reads its end. The [datagrams] it had received and
 * no receive had taken go to the datagram receives after the end. Built once inside at the end, immutable after; any
 * thread reads it.
 */
internal class HeldReads(
    private val held: Map<Long, HeldStream>,
    private val live: Map<Long, HeldTake>,
    val datagrams: HeldDatagrams = HeldDatagrams.None,
    /** The streams whose send side still owed the peer bytes when the connection ended. */
    val undelivered: UndeliveredStreams = UndeliveredStreams.None,
) {
    /** How many streams still owe their reader something, and how many bytes they hold for it: for the end's fact. */
    fun unread(): Unread {
        var bytes = 0L
        var streams = 0L
        for (one in held.values) {
            if (one.owed() == Owed.Yes) {
                streams++
                bytes += one.remaining()
            }
        }
        return Unread(streams, bytes, datagrams.left().toLong())
    }

    /** The streams that still owe their reader something. */
    fun owing(): Set<QuicStreamId> = held.filterValues { it.owed() == Owed.Yes }.keys.mapTo(HashSet()) { QuicStreamId(it) }

    fun take(stream: QuicStreamId): HeldTake {
        val one = held.getOrElse(stream.id) { return live.getOrElse(stream.id) { HeldTake.Finished } }
        return one.take()
    }

    /** A read left [rest] of what it took of [stream]; freed when nothing was held for the stream. */
    fun back(
        stream: QuicStreamId,
        rest: PlatformBuffer,
    ): Unit = held.getOrElse(stream.id) { return rest.freeIfNeeded() }.back(rest)

    fun owed(stream: QuicStreamId): Owed = held.getOrElse(stream.id) { return Owed.No }.owed()

    fun free(stream: QuicStreamId): Unit = held.getOrElse(stream.id) { return }.free()

    /** The caller is done with the connection: what no read or receive took is freed; one after this meets the close. */
    fun freeAll() {
        held.values.forEach { it.free() }
        datagrams.freeAll()
    }
}

/** What an ended connection still held for reads that had not come: [streams] streams with [bytes] bytes, and [messages] messages. */
internal class Unread(
    val streams: Long,
    val bytes: Long,
    val messages: Long,
)
