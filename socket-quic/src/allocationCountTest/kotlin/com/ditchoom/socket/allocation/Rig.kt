package com.ditchoom.socket.allocation

// Shared by the allocation gates of every module that has them (socket-quic-quiche, socket-http3): each compiles this
// directory, and its platform's counter beside it, into its own Kotlin/Native and Android instrumented tests.

/**
 * [ops] runs of [op] make one round; the platform warms up with rounds of its own first. Each [op] is a tail call or no
 * suspend call at all, so the rig adds no continuation of its own to what is counted (a suspend lambda would add one).
 */
internal abstract class Rig(
    val ops: Int,
) {
    abstract suspend fun op()
}

/** Rounds' totals as per-operation least, median and most. */
internal class Spread(
    val min: Double,
    val median: Double,
    val max: Double,
) {
    override fun toString() = "${min.oneDecimal()} (median ${median.oneDecimal()}, max ${max.oneDecimal()})"

    companion object {
        fun of(
            totals: List<Long>,
            ops: Int,
        ): Spread {
            val sorted = totals.sorted().map { it.toDouble() / ops }
            return Spread(sorted.first(), sorted[sorted.size / 2], sorted.last())
        }
    }
}

private fun Double.oneDecimal(): String =
    kotlin.math
        .round(this * 10)
        .toLong()
        .let { "${it / 10}.${kotlin.math.abs(it % 10)}" }
