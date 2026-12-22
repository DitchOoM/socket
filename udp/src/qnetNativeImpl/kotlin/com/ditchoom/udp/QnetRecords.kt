@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.udp.qnet.udp_get_i32
import com.ditchoom.udp.qnet.udp_get_i64
import com.ditchoom.udp.qnet.udp_put_i32
import com.ditchoom.udp.qnet.udp_put_i64
import kotlinx.cinterop.ExperimentalForeignApi

// The integers of qnet's records at an address in native memory (QnetRecord.kt lays them out), as C calls with plain integers: these make
// no object, where a typed pointer's accessors make several each time.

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
