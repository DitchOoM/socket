package com.ditchoom.socket.quic.core.conn

import com.ditchoom.socket.quic.core.udp.NativeBytes

/** The [length] bytes at [offset] as lowercase hex, as a trace line carries a payload. */
internal fun NativeBytes.hex(
    offset: Int,
    length: Int,
): String {
    val out = StringBuilder(length * 2)
    for (k in offset until offset + length) {
        val b = byteAt(k)
        out.append(HEX[b ushr 4]).append(HEX[b and 0xF])
    }
    return out.toString()
}

private const val HEX = "0123456789abcdef"
