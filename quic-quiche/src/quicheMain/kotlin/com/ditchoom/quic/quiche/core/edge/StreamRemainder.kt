package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.core.stream.StreamBytes
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** What follows the bytes a [FrameReader] is shown. */
internal sealed interface StreamAfter {
    /** More may come: a frame that is not whole yet is left unread and shown again with what comes. */
    data object More : StreamAfter

    /** Nothing more comes: what is left unread is lost, so a frame that is not whole was cut short. */
    sealed interface Over : StreamAfter

    /** The peer's FIN. */
    data object Finished : Over

    class Reset(
        val code: QuicAppErrorCode,
    ) : Over

    /** The connection ended, or quiche let the stream go: the connection's own end says how. */
    data object Gone : Over
}

/** Whether a [FrameReader] can take more bytes now. */
internal enum class ReaderRoom {
    More,

    /** No: nothing more is taken from the stream until the next [StreamRemainder.offer], so the peer is held back. */
    Hold,
}

/** A reader with no memory of its own: shown a stream's bytes for the length of one call. */
internal fun interface FrameReader {
    /** Takes what it can by reading [bytes] forward; [after] says what the rest is worth. */
    fun onBytes(
        bytes: ReadBuffer,
        after: StreamAfter,
    ): ReaderRoom
}

/** How an [StreamRemainder.offer] ended. */
internal enum class FrameOffer {
    /** The stream has no more now: offered again when it is readable. */
    Dry,

    /** The reader holds: offered again when it says so, whether the connection lives then or not. */
    Held,

    /** The reader left a whole [StreamRemainder.most] of bytes: a frame longer than the stream may hold. */
    TooLong,

    /** The reader was shown the stream's end; what it left is dropped. */
    Over,
}

/** The connection's one buffer that streams' bytes are shown in: taken from [factory] for the first, given back by [free]. */
@Confined
internal class LentRoom(
    private val factory: BufferFactory,
    val size: Int,
) {
    private val made = ArrayList<PlatformBuffer>(1)

    fun open(): PlatformBuffer {
        if (made.isEmpty()) made += factory.allocate(size.bytes)
        return made[0]
    }

    fun free() {
        for (buffer in made) buffer.freeNativeMemory()
        made.clear()
    }
}

/**
 * The bytes of one stream that its [FrameReader] was shown and left: part of a frame, as quiche cannot show a byte twice. A
 * reader that takes everything costs its stream nothing, its bytes pass through the connection's [LentRoom]; one that stops
 * inside a frame has what it left copied once into memory of [factory], where the rest joins it, until it is taken. At most
 * [most] bytes are kept, and none is taken from the stream while the reader holds.
 *
 * It reads a live stream and what a connection's end kept of one alike, so a reader that held when the connection ended goes on
 * where it stopped: with what is left here, then with what the end kept, then the end.
 */
@Confined
internal class StreamRemainder(
    private val factory: BufferFactory,
    val most: Int,
) {
    private sealed interface Kept {
        data object Nothing : Kept

        /** The bytes from [from] until [until] of [buffer], [size] long. */
        class Bytes(
            val buffer: PlatformBuffer,
            val size: Int,
            var from: Int,
            var until: Int,
        ) : Kept
    }

    private var kept: Kept = Kept.Nothing

    /** Whether the reader held at its last call: the next offer then begins with what is kept, though nothing came since. */
    private var last = ReaderRoom.More

    /** How many bytes wait for the reader. */
    fun size(): Int =
        when (val now = kept) {
            is Kept.Nothing -> 0
            is Kept.Bytes -> now.until - now.from
        }

    /** Shows [reader] what it left and what [stream] has, until the one is dry or the other holds. */
    fun offer(
        stream: StreamBytes,
        through: LentRoom,
        reader: FrameReader,
    ): FrameOffer {
        while (true) {
            val before = size()
            val answer =
                when (val now = kept) {
                    is Kept.Nothing -> showLent(stream, through, reader)
                    is Kept.Bytes -> showKept(stream, roomIn(now), reader)
                }
            when (answer) {
                Shown.Dry -> return FrameOffer.Dry
                Shown.Held -> return FrameOffer.Held
                Shown.Over -> return FrameOffer.Over.also { free() }
                Shown.Again -> if (size() >= most && size() >= before) return FrameOffer.TooLong
            }
        }
    }

    /** What is left goes back unread. */
    fun free() {
        when (val now = kept) {
            is Kept.Bytes -> now.buffer.freeNativeMemory()
            is Kept.Nothing -> return
        }
        kept = Kept.Nothing
    }

    private enum class Shown { Again, Dry, Held, Over }

    private fun showLent(
        stream: StreamBytes,
        through: LentRoom,
        reader: FrameReader,
    ): Shown {
        val lent = through.open()
        return taking(stream, lent, 0, through.size) { count, after ->
            if (count == 0 && after is StreamAfter.More) return Shown.Dry
            show(lent, 0, count, after, reader) { at ->
                if (at < count && after is StreamAfter.More) keep(lent, at, count)
            }
        }
    }

    private fun showKept(
        stream: StreamBytes,
        now: Kept.Bytes,
        reader: FrameReader,
    ): Shown =
        taking(stream, now.buffer, now.until, now.size) { count, after ->
            if (count == 0 && after is StreamAfter.More && last == ReaderRoom.More) return Shown.Dry
            now.until += count
            show(now.buffer, now.from, now.until, after, reader) { at ->
                now.from = at
                if (at == now.until) free()
            }
        }

    private inline fun show(
        from: PlatformBuffer,
        start: Int,
        until: Int,
        after: StreamAfter,
        reader: FrameReader,
        left: (at: Int) -> Unit,
    ): Shown {
        from.setLimit(until)
        from.position(start)
        last = reader.onBytes(from, after)
        left(from.position())
        if (after is StreamAfter.Over) return Shown.Over
        return when (last) {
            ReaderRoom.More -> Shown.Again
            ReaderRoom.Hold -> Shown.Held
        }
    }

    private inline fun taking(
        stream: StreamBytes,
        into: PlatformBuffer,
        at: Int,
        size: Int,
        then: (count: Int, after: StreamAfter) -> Shown,
    ): Shown {
        val address = NativeBytes.writingTo(into, { it }, { raise(Raised.FactoryNotNative(into), QuicCloseCircumstance.Ended) })
        return stream.take(address + at, size - at).fold(
            more = { then(it, StreamAfter.More) },
            last = { then(it, StreamAfter.Finished) },
            nothingYet = { then(0, StreamAfter.More) },
            gone = { then(0, StreamAfter.Gone) },
            reset = { code -> then(0, StreamAfter.Reset(code)) },
            error = { then(0, StreamAfter.Gone) },
        )
    }

    private fun keep(
        lent: PlatformBuffer,
        at: Int,
        until: Int,
    ) {
        kept = moved(lent, at, until, roomFor(until - at))
    }

    /** [now], with room after its bytes for more: moved to a larger or a fresh buffer when there is none. */
    private fun roomIn(now: Kept.Bytes): Kept.Bytes {
        if (now.until < now.size) return now
        val grown = moved(now.buffer, now.from, now.until, roomFor(now.until - now.from))
        now.buffer.freeNativeMemory()
        kept = grown
        return grown
    }

    /** Twice what is there, so a long frame is moved a few times and not at every read; one byte over [most] shows it is too long. */
    private fun roomFor(bytes: Int): Int = (bytes * 2).coerceIn(LEAST, maxOf(LEAST, most + 1)).coerceAtLeast(bytes + 1)

    private fun moved(
        from: PlatformBuffer,
        at: Int,
        until: Int,
        size: Int,
    ): Kept.Bytes {
        val into = factory.allocate(size.bytes)
        into.set(0, from, at, until - at)
        return Kept.Bytes(into, size, 0, until - at)
    }

    private companion object {
        /** The smallest memory a remainder takes. */
        const val LEAST = 256
    }
}
