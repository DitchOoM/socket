package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/** The numbers a datagram option or a cache size is checked against. Closed. */
@InternalIoApi
enum class RangedValue {
    HopLimit,
    Dscp,
    InterfaceIndex,
    PeerCacheSize,
    Port,
}

/** A [RangedValue] was given [value], which it does not take. */
@InternalIoApi
class OutOfRange(
    val what: RangedValue,
    val value: Long,
) : IllegalArgumentException()
