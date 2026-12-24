@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace

/**
 * Marks what records real traffic: every byte a session's machine is offered, and every call the app makes, are kept as
 * they were, passwords and messages included. The compiler asks for the opt-in so it shows in review. Nothing is written
 * or sent by itself: only a sink you chose takes them.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
public annotation class RecordsRealBytes

/**
 * What a recording keeps of the bytes a machine wrote: [Checksum] (the default: a sum of them, so nothing real is in the file and a
 * replay can say only that they differ) or [Keep] (the bytes themselves, for a test recording: a replay says the first byte that
 * differs). Kept bytes are real data, counted in the recorder's budget, and are searched by a scrub.
 */
@ExperimentalSansIoApi
public sealed interface SentBytes {
    /** A checksum of what was written. */
    public object Checksum : SentBytes {
        override fun toString(): String = "SentBytes.Checksum"
    }

    /** What was written, byte for byte. */
    public object Keep : SentBytes {
        override fun toString(): String = "SentBytes.Keep"
    }
}

/**
 * Whether the sessions run on a transport keep their replay inputs ([Replay.Inputs]) in a recorder: [Off] (the default: one
 * load and one type check at each input, nothing built, no clock read, nothing allocated) or [On]. Runtimes read it
 * ([Transport.replay]); apps use `withReplay`.
 */
@ExperimentalSansIoApi
public sealed class Replaying {
    /** Keeps nothing. */
    public object Off : Replaying() {
        override fun toString(): String = "Replaying.Off"
    }

    /**
     * Keeps every input of a session in [recorder], stamped by [clock]. The bytes it copies come from [memory], the factory the
     * config names, and the recorder's budget counts the memory they keep from it exactly.
     */
    public class On internal constructor(
        public val recorder: Recorder<out Replayable>,
        public val clock: Clock,
        public val memory: BufferFactory,
        /** What is kept of the bytes the machines write. */
        public val sent: SentBytes,
    ) : Replaying() {
        /** Where the copies lie: small ones share cells of [memory]. */
        internal val pieces: KeptPieces = recorder.piecesIn(memory)

        /** Keeps [fact] as told now. Never throws into the caller, never waits. */
        internal fun keep(fact: Observed) = recorder.add(clock.now(), fact)

        /**
         * A copy of [length] bytes of [src] from [offset] in this memory, owned: closing the segments gives them back. The
         * caller asks [Recorder.admits] first, so a recording that cannot keep them copies nothing.
         */
        internal fun copy(
            src: ReadBuffer,
            offset: Int,
            length: Int,
        ): ByteSegments {
            val copy = pieces.room(length)
            copy.write(src, offset, length)
            copy.resetForRead()
            return byteSegmentsOfChunk(copy)
        }

        /** A copy of all the bytes of [src] in this memory, owned; [src] is not moved. The caller asks [Recorder.admits] first. */
        internal fun copyOf(src: ByteSegments): ByteSegments {
            val size = src.size.inWholeBytes.toInt()
            val copy = pieces.room(size)
            src.forEachRunInPlace { copy.write(it, it.position(), it.remaining()) }
            copy.resetForRead()
            return byteSegmentsOfChunk(copy)
        }

        /** The lane of [layer] (`tcp`) for the connection named [at]: a layer below the session tells its events to this recording through it. */
        public fun lane(
            at: Where.Session,
            layer: String,
        ): LayerLane = LayerLane(this, at, layer)

        override fun toString(): String = "Replaying.On($recorder)"
    }

    /** This, reading time on [clock]; [Off] stays [Off]. */
    public fun timedBy(clock: Clock): Replaying =
        when (this) {
            is Off -> this
            is On -> On(recorder, clock, memory, sent)
        }

    /** This, copying bytes into [memory]; [Off] stays [Off]. */
    public fun copyingInto(memory: BufferFactory): Replaying =
        when (this) {
            is Off -> this
            is On -> On(recorder, clock, memory, sent)
        }

    /** This, keeping [sent] of what machines write; [Off] stays [Off]. */
    public fun keeping(sent: SentBytes): Replaying =
        when (this) {
            is Off -> this
            is On -> On(recorder, clock, memory, sent)
        }

    public companion object {
        /**
         * [recorder] keeping every input, stamped by [clock], its bytes copied into [memory]. Only a recorder that keeps the
         * start ([Replayable]) can: a recording of the last facts cannot be replayed. [sent] is what is kept of the bytes the
         * machines write: a checksum, or [SentBytes.Keep] the bytes.
         */
        @RecordsRealBytes
        public fun of(
            recorder: Recorder<out Replayable>,
            clock: Clock,
            memory: BufferFactory,
            sent: SentBytes = SentBytes.Checksum,
        ): Replaying = On(recorder, clock, memory, sent)
    }
}
