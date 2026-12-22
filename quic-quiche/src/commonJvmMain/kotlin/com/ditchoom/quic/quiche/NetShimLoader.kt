package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.NativeAddressAccess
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
@OptIn(InternalQnetApi::class, InternalIoApi::class)
internal fun SetupLaneProof.loadNetShim(): NetShim {
    try {
        QnetLibrary.jni()
    } catch (absent: QnetLoadRefusal.LibraryAbsent) {
        // The refusal that names the quic-quiche-natives artifact to add, which brings the library of its host.
        throw QuicRefusedException(HostNatives.ofThisJvm().missingNatives)
    }
    when (val access = NativeAddressAccess.probe()) {
        is NativeAddressAccess.Open -> Unit
        is NativeAddressAccess.Closed -> throw QuicRefusedException(QuicRefusal.Platform.NativeAccessClosed(access.flag))
    }
    return JniNetShim
}
