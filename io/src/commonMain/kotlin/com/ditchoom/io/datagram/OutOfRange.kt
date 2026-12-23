package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/** The numbers of the datagram API that take a range. May grow: use `else`. */
@InternalIoApi
enum class RangedValue {
    HopLimit,
    Dscp,
    InterfaceIndex,
    PeerCacheSize,
    Port,
    SlotCount,
    SlotBytes,
    LoopThreads,
}

/** The setting [what] was given [value], and takes [range]. */
@InternalIoApi
class OutOfRange(
    val what: RangedValue,
    val value: Long,
    val range: LongRange,
) : IllegalArgumentException() {
    override val message: String get() = "$what takes ${range.first} to ${range.last}, not $value"
}
