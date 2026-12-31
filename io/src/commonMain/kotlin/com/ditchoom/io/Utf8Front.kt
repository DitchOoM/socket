package com.ditchoom.io

/** This text as a frame with room for [maxBytes] of UTF-8 can carry it: whole, or its longest front that fits and ends between two characters. */
@InternalIoApi
fun String.utf8Front(maxBytes: Int): String {
    // No char is more than 3 bytes (a pair is 4 for 2 chars), so most texts are not looked through.
    if (length <= maxBytes / 3) return this
    var bytes = 0
    var at = 0
    while (at < length) {
        val char = this[at]
        val pair = char.isHighSurrogate() && at + 1 < length && this[at + 1].isLowSurrogate()
        bytes +=
            when {
                pair -> 4
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                else -> 3
            }
        if (bytes > maxBytes) return substring(0, at)
        at += if (pair) 2 else 1
    }
    return this
}
