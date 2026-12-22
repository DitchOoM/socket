@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.NativeAddressAccess
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey

// The integers qnet's records are made of, read and written at an address in native memory. A record keeps an address as its
// family (4 or 6, 0 for none), its port, and the two halves of the address, as PeerKey does. The link's per-pass scratch and the
// one-time reads at open both go through these.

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

/** The factory the engine was given makes memory C cannot address. */
internal class UnsupportedMemory : RuntimeException()

/** The JVM keeps `java.nio` closed to the read of a direct buffer's address: [flag] opens it. */
internal class NativeAccessClosedException(
    val flag: String,
) : RuntimeException(flag)

/**
 * Native memory a link keeps for its records, from the injected factory. Replaced by a larger block when a pass needs more, which
 * happens until the biggest pass has been seen and never after.
 */
internal class Scratch private constructor(
    private val buffer: PlatformBuffer,
    val address: Long,
    val bytes: Int,
) {
    /** A larger block, made before this one is given back: the one that holds at least [needed] bytes. */
    fun grown(
        factory: BufferFactory,
        needed: Int,
    ): Scratch {
        val next = of(factory, maxOf(needed, bytes * 2))
        free()
        return next
    }

    fun free() = buffer.freeNativeMemory()

    fun putInt(
        at: Int,
        value: Int,
    ) = putInt(address + at, value)

    fun getInt(at: Int): Int = getInt(address + at)

    fun putLong(
        at: Int,
        value: Long,
    ) = putLong(address + at, value)

    fun getLong(at: Int): Long = getLong(address + at)

    /** Writes [key] as the address record at [at]; a key of no family is the record of no address. */
    fun putKey(
        at: Int,
        key: PeerKey,
    ) = putKey(address + at, key)

    /** Zeroes the block: a spec block is read by C as a whole. */
    fun clear() {
        var at = 0
        while (at + 8 <= bytes) {
            putLong(at, 0L)
            at += 8
        }
        while (at < bytes) {
            UnsafeMemory.putByte(address + at, 0)
            at++
        }
    }

    companion object {
        fun of(
            factory: BufferFactory,
            bytes: Int,
        ): Scratch {
            val buffer = factory.allocate(bytes.bytes)
            val address =
                try {
                    buffer.nativeMemoryAccess?.nativeAddress?.toLong()
                } catch (closed: UnsupportedOperationException) {
                    buffer.freeNativeMemory()
                    throw nativeAccessClosed()
                } ?: run {
                    buffer.freeNativeMemory()
                    throw UnsupportedMemory()
                }
            return Scratch(buffer, address, bytes)
        }
    }
}

/** The refusal of a JVM that keeps `java.nio` closed, with the flag the buffer library's module needs. */
private fun nativeAccessClosed(): RuntimeException =
    when (val access = NativeAddressAccess.probe()) {
        is NativeAddressAccess.Closed -> NativeAccessClosedException(access.flag)
        is NativeAddressAccess.Open -> UnsupportedMemory()
    }
