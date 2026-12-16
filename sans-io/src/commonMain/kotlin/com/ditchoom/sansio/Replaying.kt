@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk

/**
 * Marks what records real traffic: every byte a session's machine is offered, and every call the app makes, are kept as
 * they were, passwords and messages included. The compiler asks for the opt-in so it shows in review. Nothing is written
 * or sent by itself: only a sink you chose takes them.
 */
@RequiresOptIn(
    message = "This records the real bytes of the session: passwords, tokens and messages. Keep the recording where you would keep them.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
public annotation class RecordsRealBytes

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
     * config names, and are counted in the recorder's budget exactly.
     */
    public class On internal constructor(
        public val recorder: Recorder<out Replayable>,
        public val clock: Clock,
        public val memory: BufferFactory,
    ) : Replaying() {
        /** Keeps [fact] as told now. Never throws into the caller, never waits. */
        internal fun keep(fact: Traced) = recorder.add(clock.now(), fact)

        /**
         * A copy of [length] bytes of [src] from [offset] in this memory, owned: closing the segments gives them back. The
         * caller asks [Recorder.admits] first, so a recording that cannot keep them copies nothing.
         */
        internal fun copy(
            src: ReadBuffer,
            offset: Int,
            length: Int,
        ): ByteSegments {
            val copy = memory.allocate(length.bytes)
            copy.write(src, offset, length)
            copy.resetForRead()
            return byteSegmentsOfChunk(copy)
        }

        override fun toString(): String = "Replaying.On($recorder)"
    }

    /** This, reading time on [clock]; [Off] stays [Off]. */
    public fun timedBy(clock: Clock): Replaying =
        when (this) {
            is Off -> this
            is On -> On(recorder, clock, memory)
        }

    /** This, copying bytes into [memory]; [Off] stays [Off]. */
    public fun copyingInto(memory: BufferFactory): Replaying =
        when (this) {
            is Off -> this
            is On -> On(recorder, clock, memory)
        }

    public companion object {
        /**
         * [recorder] keeping every input, stamped by [clock], its bytes copied into [memory]. Only a recorder that keeps the
         * start ([Replayable]) can: a recording of the last facts cannot be replayed.
         */
        @RecordsRealBytes
        public fun of(
            recorder: Recorder<out Replayable>,
            clock: Clock,
            memory: BufferFactory,
        ): Replaying = On(recorder, clock, memory)
    }
}
