package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.core.udp.NativeBytes

/** The native memory one rig makes for itself, given back together: nothing else frees it. Used on the test's thread. */
internal class RigMemory {
    private val made = ArrayList<NativeBytes>()

    /** [bytes] zeroed bytes, freed with the rig. */
    fun native(bytes: Int): NativeBytes = nativeBytes(bytes).also { made += it }

    /** Nothing uses the rig any more. */
    fun free() {
        made.forEach(NativeBytes::free)
        made.clear()
    }
}
