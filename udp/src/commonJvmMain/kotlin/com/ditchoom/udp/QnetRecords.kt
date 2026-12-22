package com.ditchoom.udp

import com.ditchoom.buffer.UnsafeMemory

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
