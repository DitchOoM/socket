package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/**
 * What one read of a [QuicReadSeam] came to: the value its block made of the bytes, or why there were none. The
 * buffer the block saw is already back with the stream. No outcome of a read is an exception.
 *
 * ```kotlin given="receive: QuicReceiveStream, parse: (com.ditchoom.io.Lent) -> String"
 * val user = receive.read { parse(this) }.orReturn { return Outcome.failed(it) }
 * ```
 *
 * A read that returns a value without waiting allocates nothing for it.
 */
@InternalQuicApi
@JvmInline
value class ScopedRead<out R>
    @PublishedApi
    internal constructor(
        @PublishedApi internal val held: Any?,
    ) {
        /** [data] of the block's value, or [noData] of why the read had no bytes. */
        inline fun <T> fold(
            data: (R) -> T,
            noData: (NoData) -> T,
        ): T =
            when (val now = held) {
                is NoData -> noData(now)
                is Kept -> {
                    @Suppress("UNCHECKED_CAST")
                    data(now.value as R)
                }
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    data(now as R)
                }
            }

        override fun toString(): String = fold({ "Data($it)" }, { it.toString() })

        /** Why a read gave its block no bytes. */
        sealed interface NoData : NextFrame<Nothing>

        /** The stream gives no more bytes. */
        sealed interface End : NoData {
            /** The peer finished the stream, and every byte it sent was read. */
            data object PeerFinished : End

            /** The peer reset the stream with [code]. */
            @Value
            class PeerReset(
                val code: QuicAppErrorCode,
            ) : End {
                override fun toString(): String = "PeerReset($code)"
            }

            /**
             * The connection ended with [end] before the peer finished or reset the stream, and every byte the
             * connection held for it was read.
             */
            @Value
            class ConnectionEnded(
                val end: QuicConnectionEnd,
            ) : End {
                override fun toString(): String = "ConnectionEnded($end)"
            }
        }

        /**
         * The stream ended as [end] says with fewer bytes left than the read asked for in one piece. The stream keeps them, so this is no
         * [End] and asking for as many again answers the same. Read again with [ReadAtLeast.Any] for the rest, which then ends as [end]
         * says, or stop the stream ([QuicReadSeam.stop]), which lets the rest go.
         */
        @Value
        class EndedShort(
            val end: End,
        ) : NoData {
            override fun toString(): String = "EndedShort($end)"
        }

        /** The read's deadline passed with no bytes. The stream can still be read. */
        data object DeadlinePassed : NoData

        /** A frame a receive took broke its rule as [failure] says. The stream was stopped and gives no more. */
        @Value
        class Broken(
            val failure: QuicFrameFailure,
        ) : NoData {
            override fun toString(): String = "Broken($failure)"
        }

        /** A value that is itself a [NoData], kept apart from the reason a read had none. */
        @PublishedApi
        internal class Kept(
            @PublishedApi internal val value: Any?,
        )

        companion object {
            /** A read whose block returned [value]. */
            fun <R> data(value: R): ScopedRead<R> = ScopedRead(if (value is NoData) Kept(value) else value)

            /** A read that had no bytes, for [why]. */
            fun noData(why: NoData): ScopedRead<Nothing> = ScopedRead(why)
        }
    }

/** The block's value, or what [onNoData] makes of why the read had none; [onNoData] may leave instead. */
@InternalQuicApi
inline fun <R, T : R> ScopedRead<T>.getOrElse(onNoData: (ScopedRead.NoData) -> R): R = fold({ it }, onNoData)

/** Why a receive refused a frame: the frame cannot work as sent, so a read that ends with it is an end whose cause it is. */
@InternalQuicApi
@OptIn(ProtocolAuthor::class)
sealed interface QuicFrameFailure : Failure {
    /** The frame declares [declaredBytes], more than the [capBytes] the stream holds to assemble one. */
    @Value
    class Oversized(
        val declaredBytes: ByteCount,
        val capBytes: ByteCount,
    ) : QuicFrameFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall
    }

    /** [capBytes] are held and the decoder still cannot tell the frame's size. */
    @Value
    class Unsized(
        val capBytes: ByteCount,
    ) : QuicFrameFailure {
        override val kind: FailureKind get() = FailureKind.peerBroken
    }

    /** The decoder rejected the frame's bytes with [rejection]. */
    @Value
    class Rejected(
        val rejection: Exception,
    ) : QuicFrameFailure {
        override val kind: FailureKind get() = FailureKind.peerBroken
    }

    /** The decoder has no way to find a frame's end in a stream. */
    data object Unframed : QuicFrameFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall
    }

    /** The receive's bound, [boundBytes], is outside one to the [mostBytes] a stream holds for one frame. */
    @Value
    class BoundOutOfRange(
        val boundBytes: ByteCount,
        val mostBytes: ByteCount,
    ) : QuicFrameFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall
    }

    /** The peer finished the stream with [heldBytes] of an incomplete frame. */
    @Value
    class Truncated(
        val heldBytes: ByteCount,
    ) : QuicFrameFailure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }
}
