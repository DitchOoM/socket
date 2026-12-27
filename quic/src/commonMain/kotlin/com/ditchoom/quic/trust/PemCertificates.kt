package com.ditchoom.quic.trust

import com.ditchoom.buffer.ReadBuffer

private const val BEGIN = "-----BEGIN CERTIFICATE-----"
private const val END = "-----END CERTIFICATE-----"

/**
 * The `BEGIN CERTIFICATE` blocks of [pem], in order; what is around them is left out. A block that never ends is kept as it is, so that
 * loading it fails instead of trusting less than was asked for without a word. The position of [pem] does not move.
 */
internal fun pemCertificates(pem: ReadBuffer): List<String> {
    val text = buildString(pem.remaining()) { for (i in pem.position() until pem.limit()) append((pem[i].toInt() and 0xFF).toChar()) }
    return buildList {
        var from = text.indexOf(BEGIN)
        while (from >= 0) {
            val end = text.indexOf(END, from)
            val until = if (end < 0) text.length else end + END.length
            add(text.substring(from, until) + "\n")
            from = text.indexOf(BEGIN, until)
        }
    }
}
