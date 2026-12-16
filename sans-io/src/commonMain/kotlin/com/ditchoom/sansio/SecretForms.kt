@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer

/** The other forms of a secret that a scrub searches for: percent-encoded, and base64 at each of its three alignments. */
internal object SecretForms {
    /** A form shorter than this is not searched: it would match anything. */
    const val MIN_DERIVED = 4

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val UPPER_HEX = "0123456789ABCDEF"
    private const val LOWER_HEX = "0123456789abcdef"

    /** Every derived form of [secret] (its bytes, from 0 to its limit) as text of ASCII characters. */
    fun of(secret: PlatformBuffer): List<String> =
        buildList {
            add(percent(secret, UPPER_HEX))
            add(percent(secret, LOWER_HEX))
            for (alignment in 0..2) add(base64(secret, alignment))
        }

    private fun percent(
        secret: PlatformBuffer,
        hex: String,
    ): String {
        val out = StringBuilder()
        for (i in 0 until secret.limit()) {
            val b = secret[i].toInt() and 0xff
            val c = b.toChar()
            if (b < 0x80 && (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' || c == '~')) {
                out.append(c)
            } else {
                out.append('%').append(hex[b ushr 4]).append(hex[b and 15])
            }
        }
        return out.toString()
    }

    /**
     * The characters of the base64 text of [alignment] bytes followed by the secret that depend on the secret's bytes alone:
     * not the first ones (they hold the bytes before) and not the last one that holds bits of the byte after.
     */
    private fun base64(
        secret: PlatformBuffer,
        alignment: Int,
    ): String {
        val total = alignment + secret.limit()
        val from = (8 * alignment + 5) / 6
        val to = 8 * total / 6
        val out = StringBuilder()
        for (i in from until to) {
            val bit = 6 * i
            val byte = bit / 8
            val word = (byteAt(secret, alignment, byte) shl 8) or byteAt(secret, alignment, byte + 1)
            out.append(ALPHABET[(word ushr (10 - bit % 8)) and 63])
        }
        return out.toString()
    }

    private fun byteAt(
        secret: PlatformBuffer,
        alignment: Int,
        index: Int,
    ): Int = if (index < alignment || index - alignment >= secret.limit()) 0 else secret[index - alignment].toInt() and 0xff
}
