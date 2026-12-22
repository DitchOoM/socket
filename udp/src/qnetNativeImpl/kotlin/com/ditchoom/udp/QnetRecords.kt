@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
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

/** Where [buffer]'s memory is; managed memory has no address C could be given. */
internal fun addressOf(buffer: PlatformBuffer): NativeAddress {
    val address = buffer.nativeMemoryAccess?.nativeAddress
    return if (address == null) NativeAddress.None(DatagramRefusal.LinkRefusal.Broken.Unsupported) else NativeAddress.At(address)
}
