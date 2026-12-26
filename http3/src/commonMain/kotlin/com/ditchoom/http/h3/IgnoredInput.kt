@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the reader of one stream took from the peer that holds nothing for whoever reads: frames and capsules of an unknown type (RFC 9114
 * §9, RFC 9297 §3.3), empty DATA, interim heads, content nobody asked for. A peer may send some of it and never hears of this. After each
 * [TURN] of it the reader lets the others on its thread have a turn, where a cancel counts too, and a peer that sends [MOST] of it within
 * [WITHIN], with nothing else between, is given up (RFC 9114 §10.5). What comes slower costs little, and the reader's deadline ends it.
 *
 * One reader's, as its stream is.
 */
internal class IgnoredInput(
    private val clock: Clock,
) {
    /** What was taken since the others last had a turn. */
    private var sinceTurn = 0L

    /** What was ignored since [began]: none when the reader last had something for its caller. */
    private var ignored = 0L

    /** When [ignored] began to count. */
    private var began = 0L

    /** The reader has something for its caller. */
    fun progress() {
        if (ignored != 0L) ignored = 0L
    }

    /** A frame, capsule or instruction with [payload] bytes was read and ignored. */
    fun ignore(payload: Int) {
        if (ignored == 0L) began = clock.now().raw
        ignored += UNIT + payload
        discard(payload)
    }

    /** [bytes] were read of content of which any amount may arrive: they count for the others' turn alone. */
    fun discard(bytes: Int) {
        sinceTurn += UNIT + bytes
    }

    /** What the reader does before it reads on. */
    fun next(): BeforeReading {
        if (ignored >= MOST) {
            if ((clock.now().raw - began).nanoseconds < WITHIN) return BeforeReading.GiveUp
            // Slow enough: the count begins again.
            ignored = 0L
        }
        if (sinceTurn < TURN) return BeforeReading.Nothing
        sinceTurn = 0L
        return BeforeReading.OthersTurn
    }

    companion object {
        /** Of a reader that ignored nothing yet: never written to. */
        val Nothing = IgnoredInput(NoClock)

        /** Counted for each frame beside its payload, whose own bytes say little of what it costs to read: the longest head there is. */
        const val UNIT = 16

        /** Well under a millisecond of work on a computer, a few on a phone. */
        const val TURN = 64 * 1024

        /** Far more than a peer that pads or greases its streams sends between two pieces of content. */
        const val MOST = 1024 * 1024

        private val WITHIN = 10.seconds

        /** What an interim head counts for: it is decoded, field by field, before it is ignored. */
        const val INTERIM_HEAD = 1024
    }

    private object NoClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }
}

/** What a reader does before its next read, as its [IgnoredInput] says. */
internal enum class BeforeReading {
    Nothing,

    /** The others on its thread run first: the reader yields, where a cancel counts too. */
    OthersTurn,

    /** The peer sent nothing else for too long: the stream is read no further. */
    GiveUp,
}

/** The violation of a peer that [IgnoredInput] gave up. */
internal fun onlyIgnored(): Http3Violation = Http3Violation.Abuse.NothingButIgnored(IgnoredInput.MOST.bytes)
