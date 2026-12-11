package com.ditchoom.quic.quiche.core.observe

/**
 * Why a stream's steps changed sides: the rule of the steer that fired, with the measures it fired on. A move is rare, so
 * a reason is made for the move and for no step; it packs into one record word of the connection's trail ([kind], [word]).
 */
internal sealed interface MoveWhy {
    /** [count] long steps since the stream's last calm window; the last two, [previousMicros] and [latestMicros] long. */
    data class LongSteps(
        val count: Int,
        val previousMicros: Long,
        val latestMicros: Long,
    ) : MoveWhy

    /** The stream's steps took [streamMicros] of the loop's window, a loop [busyPermille] busy (sustained) with [handlerPermille] in handler steps; [streamPermille] of its last window was the stream's own. */
    data class Hog(
        val streamMicros: Long,
        val busyPermille: Int,
        val handlerPermille: Int,
        val streamPermille: Int,
    ) : MoveWhy

    /** The connection's streams moved together: its loop was [busyPermille] busy, sustained, or they came back together. */
    data class Connection(
        val busyPermille: Int,
    ) : MoveWhy

    /** The stream came back after [calmWindows] calm windows, of the [need] its return waited for. */
    data class Return(
        val calmWindows: Int,
        val need: Int,
    ) : MoveWhy

    companion object {
        const val LONG_STEPS = 0
        const val HOG = 1
        const val CONNECTION = 2
        const val RETURN = 3

        /** The reason a trail record's [kind] and [word] say. */
        fun of(
            kind: Int,
            word: Long,
        ): MoveWhy =
            when (kind) {
                LONG_STEPS -> LongSteps((word and 0xFF).toInt(), (word ushr 8) and MICROS_MASK, (word ushr 32) and MICROS_MASK)
                HOG ->
                    Hog(
                        word and MICROS_MASK,
                        ((word ushr 24) and PERMILLE_MASK).toInt(),
                        ((word ushr 35) and PERMILLE_MASK).toInt(),
                        ((word ushr 46) and PERMILLE_MASK).toInt(),
                    )
                CONNECTION -> Connection((word and PERMILLE_MASK).toInt())
                else -> Return((word and INT_MASK).toInt(), (word ushr 32).toInt())
            }
    }
}

private const val BYTE_MAX = 255
private const val INT_MASK = 0xFFFF_FFFFL
private const val MICROS_MASK = 0xFF_FFFFL
private const val PERMILLE_MASK = 0x7FFL

private fun cap(micros: Long): Long = minOf(micros, MICROS_MASK)

private fun permille(value: Int): Long = value.toLong().coerceIn(0L, PERMILLE_MASK)

/** Which rule: the record's detail bits. */
internal val MoveWhy.kind: Int
    get() =
        when (this) {
            is MoveWhy.LongSteps -> MoveWhy.LONG_STEPS
            is MoveWhy.Hog -> MoveWhy.HOG
            is MoveWhy.Connection -> MoveWhy.CONNECTION
            is MoveWhy.Return -> MoveWhy.RETURN
        }

/** The measures, packed: the record's value word. */
internal val MoveWhy.word: Long
    get() =
        when (this) {
            is MoveWhy.LongSteps -> minOf(count, BYTE_MAX).toLong() or (cap(previousMicros) shl 8) or (cap(latestMicros) shl 32)
            is MoveWhy.Hog ->
                cap(streamMicros) or (permille(busyPermille) shl 24) or (permille(handlerPermille) shl 35) or
                    (permille(streamPermille) shl 46)
            is MoveWhy.Connection -> permille(busyPermille)
            is MoveWhy.Return -> (calmWindows.toLong() and INT_MASK) or (need.toLong() shl 32)
        }

/** What a trail and a trace say of this reason. */
internal fun MoveWhy.said(): String =
    when (this) {
        is MoveWhy.LongSteps -> "long steps $count, the last two $previousMicros us and $latestMicros us"
        is MoveWhy.Hog ->
            "hog: stream $streamMicros us of the window, loop busy $busyPermille, handler $handlerPermille, " +
                "stream's last $streamPermille per mille"
        is MoveWhy.Connection -> "connection's streams together, loop busy $busyPermille per mille"
        is MoveWhy.Return -> "return after $calmWindows calm windows of $need"
    }
