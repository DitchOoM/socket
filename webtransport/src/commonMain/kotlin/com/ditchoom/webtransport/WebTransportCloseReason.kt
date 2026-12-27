package com.ditchoom.webtransport

import com.ditchoom.transport.InternalSocketApi

/** The most UTF-8 bytes a close's reason may have (draft-ietf-webtrans-http3-17 section 6). */
private const val MAX_REASON_BYTES = 1024

/** [reason] as a close can carry it: whole, or the longest front of it that fits 1024 bytes of UTF-8 and ends between two characters. */
@InternalSocketApi
fun closeReasonOf(reason: String): String {
    // No char is more than 3 bytes (a pair is 4 for 2 chars), so most reasons are not looked through.
    if (reason.length <= MAX_REASON_BYTES / 3) return reason
    var bytes = 0
    var at = 0
    while (at < reason.length) {
        val char = reason[at]
        val pair = char.isHighSurrogate() && at + 1 < reason.length && reason[at + 1].isLowSurrogate()
        bytes +=
            when {
                pair -> 4
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                else -> 3
            }
        if (bytes > MAX_REASON_BYTES) return reason.substring(0, at)
        at += if (pair) 2 else 1
    }
    return reason
}
