package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi

/**
 * Whether the JVM lets native code be handed a direct buffer's address. The JNI bindings of a JDK before 21 read it through
 * `java.nio`, which the JVM keeps closed until it is told otherwise; the buffer library answers the first read with an
 * [UnsupportedOperationException], out of whatever call made it. Asked once, at setup, this answers with the flag to add instead:
 * one text for QUIC and for UDP ([DatagramRefusal.NativeAccessClosed]). A JDK 21 or later binds through FFM and is [Open].
 */
@InternalIoApi
sealed interface NativeAddressAccess {
    data object Open : NativeAddressAccess

    /** Closed: add [flag] to the JVM arguments. */
    class Closed(
        val flag: String,
    ) : NativeAddressAccess

    companion object {
        /** Reads the address of one small direct buffer, and says whether the JVM allowed it. */
        fun probe(): NativeAddressAccess {
            val probe = BufferFactory.Default.allocate(8.bytes)
            return try {
                probe.nativeMemoryAccess?.nativeAddress
                Open
            } catch (closed: UnsupportedOperationException) {
                Closed("--add-opens java.base/java.nio=${moduleOf(probe.javaClass)}")
            } finally {
                probe.freeIfNeeded()
            }
        }
    }
}

/** The module to name in `--add-opens` for [type]: its own when it is in a named module, else `ALL-UNNAMED`; Android has no modules. */
internal expect fun moduleOf(type: Class<*>): String
