package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.PathKey

/** What a recording calls the path of an address. */
internal sealed interface PathNumber {
    /** The address's own: its place in the order the addresses came. */
    class Its(
        val value: Int,
    ) : PathNumber

    /** Every address that came after the table was full: a recording calls them all [PathNumbers.MOST]. */
    data object Shared : PathNumber
}

/**
 * The numbers a recording calls its connection's paths by. Anyone who holds a valid connection id can send from address
 * after address, so the table is bounded: the first [MOST] addresses have a number of their own.
 */
@Confined
internal class PathNumbers(
    first: PathKey,
) {
    private val numbers = hashMapOf<PathKey, PathNumber>(first to PathNumber.Its(0))

    fun of(address: PathKey): PathNumber =
        numbers[address] ?: when {
            numbers.size < MOST -> PathNumber.Its(numbers.size).also { numbers[address] = it }
            else -> PathNumber.Shared
        }

    companion object {
        const val MOST = 256
    }
}
