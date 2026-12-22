@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey

// An address record is its family (4 or 6, 0 for none), its port, the two halves of the address and the scope, as PeerKey keeps them.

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
    putInt(address + Qn.ADDRESS_SCOPE, key.scope)
}

/** The key of the address record at [address], as a new object: for the one-time reads at open. */
internal fun keyAt(address: Long): PeerKey =
    when (getInt(address)) {
        4 -> PeerKey.v4(getInt(address + 4), getLong(address + 16))
        6 -> PeerKey.v6(getInt(address + 4), getLong(address + 8), getLong(address + 16), getInt(address + Qn.ADDRESS_SCOPE))
        else -> PeerKey.Unknown
    }

/** The family of the address record whose first word is [code]: 4 or 6, anything else (0) is no address. */
internal fun familyOf(code: Int): PeerFamily =
    when (code) {
        4 -> PeerFamily.V4
        6 -> PeerFamily.V6
        else -> PeerFamily.Unknown
    }

/** Where a buffer's memory is, as far as this process may know: `addressOf` of each platform answers it. */
internal sealed interface NativeAddress {
    class At(
        val address: Long,
    ) : NativeAddress

    class None(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : NativeAddress
}

/** Memory C cannot address, for [refusal]: the factory makes no such memory, or the JVM does not let its address be read. */
internal class UnsupportedMemory(
    val refusal: DatagramRefusal.OpenRefusal,
) : RuntimeException()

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

    /** Zeroes the block, whose size is a multiple of eight: a spec block is read by C as a whole. */
    fun clear() {
        for (at in 0 until bytes step Long.SIZE_BYTES) putLong(at, 0L)
    }

    companion object {
        fun of(
            factory: BufferFactory,
            bytes: Int,
        ): Scratch {
            val buffer = factory.allocate(bytes.bytes)
            return when (val address = addressOf(buffer)) {
                is NativeAddress.At -> Scratch(buffer, address.address, bytes)
                is NativeAddress.None -> {
                    buffer.freeNativeMemory()
                    throw UnsupportedMemory(address.refusal)
                }
            }
        }
    }
}
