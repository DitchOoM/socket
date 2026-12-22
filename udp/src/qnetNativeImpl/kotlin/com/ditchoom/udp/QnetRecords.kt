@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.udp.qnet.udp_get_i32
import com.ditchoom.udp.qnet.udp_get_i64
import com.ditchoom.udp.qnet.udp_put_i32
import com.ditchoom.udp.qnet.udp_put_i64
import kotlinx.cinterop.ExperimentalForeignApi

// The integers qnet's records are made of, read and written at an address in native memory, as C calls with plain integers: these
// make no object, where a typed pointer's accessors make several each time. A record keeps an address as its family (4 or 6, 0
// for none), its port, and the two halves of the address, as PeerKey does. The link's per-pass scratch and the one-time reads at
// open both go through these.

internal fun putInt(
    address: Long,
    value: Int,
) {
    udp_put_i32(address, value)
}

internal fun getInt(address: Long): Int = udp_get_i32(address)

internal fun putLong(
    address: Long,
    value: Long,
) {
    udp_put_i64(address, value)
}

internal fun getLong(address: Long): Long = udp_get_i64(address)

/** Writes [key] as the address record at [address]; a key of no family is the record of no address. */
internal fun putKey(
    address: Long,
    key: PeerKey,
) {
    putInt(
        address,
        when (key.family) {
            PeerFamily.V4 -> 4
            PeerFamily.V6 -> 6
            PeerFamily.Unknown -> 0
        },
    )
    putInt(address + 4, key.port)
    putLong(address + 8, key.hi)
    putLong(address + 16, key.lo)
}

/** The key of the address record at [address], as a new object: for the one-time reads at open. A datagram's sender goes through a [PeerKeyTable]. */
internal fun keyAt(address: Long): PeerKey =
    when (getInt(address)) {
        4 -> PeerKey.v4(getInt(address + 4), getLong(address + 16))
        6 -> PeerKey.v6(getInt(address + 4), getLong(address + 8), getLong(address + 16))
        else -> PeerKey.Unknown
    }

/** The family of the address record whose first word is [code]: 4 or 6, anything else (0) is no address. */
internal fun familyOf(code: Int): PeerFamily =
    when (code) {
        4 -> PeerFamily.V4
        6 -> PeerFamily.V6
        else -> PeerFamily.Unknown
    }
