package com.ditchoom.quic.quiche.core.edge

/**
 * One fact, [what], that several parts of our own code hold, looked at whenever a [VirtualPair] stands still: who still says no once another
 * says yes, with the first order that showed it. The same question as `World.oneFact` asks, for a pair, which no world can step.
 */
internal class StaleCopies(
    private val what: String,
) {
    private val found = LinkedHashMap<String, String>()

    /** What each of [holders] says now, after [order]. */
    fun look(
        order: String,
        vararg holders: Pair<String, Boolean>,
    ) {
        if (holders.all { it.second } || holders.none { it.second }) return
        val know = holders.filter { it.second }.joinToString { it.first }
        val stale = holders.filterNot { it.second }.joinToString { it.first }
        if (stale !in found) found[stale] = "\"$what\": known to $know, not to $stale. After: $order"
    }

    override fun toString(): String = found.values.joinToString("\n").ifEmpty { "\"$what\": all agree" }
}
