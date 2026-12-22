package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.quic.quiche.core.ready.SetupLaneProof
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetLibrary
import com.ditchoom.udp.natives.QnetLoadRefusal

/**
 * The [NetShim] of this runtime: JNI here; on JDK 21+ the multi-release jar shadows this with the FFM binding. Only the
 * setup lane loads it, as it makes `NetStack.Native`, so code reaches `qnet` only through that stack: Windows runs the
 * JDK stack, and its library carries no `qnet`.
 *
 * The library is checked here, not in [JniNetShim]'s initialiser: an object whose initialiser threw answers every later
 * call with `NoClassDefFoundError`, never the refusal again, while [QnetLibrary.jni] repeats it.
 */
@OptIn(InternalQnetApi::class)
internal fun SetupLaneProof.loadNetShim(): NetShim {
    try {
        QnetLibrary.jni()
    } catch (absent: QnetLoadRefusal.LibraryAbsent) {
        // The refusal that names the quic-quiche-natives artifact to add, which brings the library of its host.
        throw QuicRefusedException(HostNatives.ofThisJvm().missingNatives)
    }
    requireNativeAddresses()
    return JniNetShim
}

/**
 * The JNI binding reads the address of every direct buffer it hands native code. A JDK before 21 keeps `java.nio` closed to
 * that read, and the buffer library answers with an [UnsupportedOperationException] from wherever the first buffer is read:
 * out of `connect`. Read one here, at setup, and refuse with the flag to add: for the module that holds the buffer library
 * (its module name on the module path, `ALL-UNNAMED` on the class path).
 */
private fun requireNativeAddresses() {
    val probe = BufferFactory.Default.allocate(8.bytes)
    try {
        probe.nativeMemoryAccess?.nativeAddress
    } catch (closed: UnsupportedOperationException) {
        throw QuicRefusedException(QuicRefusal.Platform.NativeAccessClosed("--add-opens java.base/java.nio=${moduleOf(probe.javaClass)}"))
    }
}

/** The name of the named module [type] is in, or `ALL-UNNAMED`; `Class.getModule` is JDK 9+, so Android answers `ALL-UNNAMED`. */
private fun moduleOf(type: Class<*>): String {
    val module = runCatching { Class::class.java.getMethod("getModule").invoke(type) }.getOrNull() ?: return "ALL-UNNAMED"
    val named = module.javaClass.getMethod("isNamed").invoke(module) as Boolean
    return if (named) module.javaClass.getMethod("getName").invoke(module) as String else "ALL-UNNAMED"
}
