package com.ditchoom.webtransport

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.utf8Front
import com.ditchoom.transport.InternalSocketApi

/** The most UTF-8 bytes a close's reason may have (draft-ietf-webtrans-http3-17 section 6). */
private const val MAX_REASON_BYTES = 1024

/** [reason] as a close can carry it: whole, or the longest front of it that fits 1024 bytes of UTF-8 and ends between two characters. */
@InternalSocketApi
@OptIn(InternalIoApi::class)
fun closeReasonOf(reason: String): String = reason.utf8Front(MAX_REASON_BYTES)
