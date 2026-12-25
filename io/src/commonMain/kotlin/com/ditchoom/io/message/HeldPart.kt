package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The part of a message that came before its last piece did, while the message is read whole: in [memory], the channel's own, so a read that
 * ends by its deadline or a cancel leaves it to the next. Pieces are joined in segments that double, so a message of many small pieces is
 * held in little more than its size.
 *
 * The reader's alone, but for [leave], which any thread may call at any time: what is held goes back once, by whoever has the turn then.
 */
@OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)
internal class HeldPart(
    private val memory: BufferFactory,
) : ChannelReader {
    private enum class Turn { Free, Taken, LeftWhileTaken, Left }

    /** What [moveTo] took: all that was held, or nothing, because the channel was left and its memory went back. */
    enum class Taken { All, Left }

    private val turn = AtomicReference(Turn.Free)
    private val segments = ArrayList<PlatformBuffer>(1)

    /** The bytes [add] was given and nothing has taken since: what is held, or was until the channel was left. The reader's. */
    var size: Int = 0
        private set

    /** Copies the unread bytes of [piece] to the end of what is held. */
    fun add(piece: ReadBuffer) {
        val before = piece.remaining()
        inTurn {
            val end = piece.limit()
            while (piece.hasRemaining()) {
                val last = lastWithRoom(piece.remaining())
                piece.setLimit(piece.position() + minOf(last.remaining(), piece.remaining()))
                last.write(piece)
                piece.setLimit(end)
            }
        }
        size += before
    }

    private fun lastWithRoom(wanted: Int): PlatformBuffer {
        if (segments.isNotEmpty() && segments.last().hasRemaining()) return segments.last()
        val segment = memory.allocate(maxOf(wanted, size.coerceIn(SMALLEST_SEGMENT, LARGEST_STEP)).bytes)
        segments += segment
        return segment
    }

    /** Copies all that is held to [whole], and lets it go. */
    fun moveTo(whole: PlatformBuffer): Taken {
        val taken =
            inTurn {
                for (segment in segments) {
                    segment.resetForRead()
                    whole.write(segment)
                }
                freeAll()
            }
        size = 0
        return taken
    }

    /** The first bytes held, ready to read and the caller's from now on ([freeIfNeeded] when done); an empty buffer when the channel was left. */
    fun takeFirst(): ReadBuffer {
        var first: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        inTurn {
            val segment = segments.removeAt(0)
            segment.resetForRead()
            first = segment
        }
        size = if (first.hasRemaining()) size - first.remaining() else 0
        return first
    }

    /** Lets go of all that is held. */
    fun clear() {
        if (size == 0) return
        inTurn { freeAll() }
        size = 0
    }

    /** Nobody reads the message on: what is held goes back now, or when the reader that is at it is done. Any thread, any number of times. */
    override fun leave() {
        while (true) {
            when (turn.load()) {
                Turn.Free ->
                    if (turn.compareAndSet(Turn.Free, Turn.Left)) {
                        freeAll()
                        return
                    }
                Turn.Taken -> if (turn.compareAndSet(Turn.Taken, Turn.LeftWhileTaken)) return
                Turn.LeftWhileTaken, Turn.Left -> return
            }
        }
    }

    private inline fun inTurn(step: () -> Unit): Taken {
        if (!turn.compareAndSet(Turn.Free, Turn.Taken)) return Taken.Left
        try {
            step()
        } finally {
            if (!turn.compareAndSet(Turn.Taken, Turn.Free)) {
                freeAll()
                turn.store(Turn.Left)
            }
        }
        return Taken.All
    }

    private fun freeAll() {
        for (segment in segments) segment.freeIfNeeded()
        segments.clear()
    }

    private companion object {
        const val SMALLEST_SEGMENT = 512
        const val LARGEST_STEP = 64 * 1024
    }
}
