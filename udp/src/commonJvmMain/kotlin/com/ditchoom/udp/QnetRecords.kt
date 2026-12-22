@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.NativeAddressAccess

// The integers of qnet's records at an address in native memory (QnetRecord.kt lays them out).

internal fun putInt(
    address: Long,
    value: Int,
) = UnsafeMemory.putInt(address, value)

internal fun getInt(address: Long): Int = UnsafeMemory.getInt(address)

internal fun putLong(
    address: Long,
    value: Long,
) = UnsafeMemory.putLong(address, value)

internal fun getLong(address: Long): Long = UnsafeMemory.getLong(address)

/** Where [buffer]'s memory is. The JVM may keep `java.nio` closed to the read of it: then the refusal names the flag that opens it. */
internal fun addressOf(buffer: PlatformBuffer): NativeAddress =
    try {
        val address = buffer.nativeMemoryAccess?.nativeAddress
        if (address == null) NativeAddress.None(DatagramRefusal.LinkRefusal.Broken.Unsupported) else NativeAddress.At(address.toLong())
    } catch (closed: UnsupportedOperationException) {
        NativeAddress.None(
            when (val access = NativeAddressAccess.probe()) {
                is NativeAddressAccess.Closed -> DatagramRefusal.NativeAccessClosed(access.flag)
                is NativeAddressAccess.Open -> DatagramRefusal.LinkRefusal.Broken.Unsupported
            },
        )
    }
