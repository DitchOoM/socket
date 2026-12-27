package com.ditchoom.http.h3

import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.readText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi

// Shared QPACK (RFC 9204) helpers used across the field-section codec, the dynamic table, and the
// stateful encoder/decoder.

/** Per-entry overhead the dynamic-table size accounting adds to name+value lengths (RFC 9204 §3.2.1). */
internal const val QPACK_ENTRY_OVERHEAD: Long = 32

/**
 * The most a field section may decode to (RFC 9114 §4.2.2: every field's name and value octets plus 32), the
 * `SETTINGS_MAX_FIELD_SECTION_SIZE` both roles advertise and hold what they receive to. Generous for real traffic
 * (cookies, CSP and Set-Cookie sets are a few KiB; Chromium accepts 256 KiB, nginx 16 KiB per header line) yet small
 * enough that a section of a few hundred encoded bytes cannot be made to hold megabytes.
 */
@ExperimentalHttpApi
@InternalHttpApi
public const val DEFAULT_MAX_FIELD_SECTION_SIZE: Long = 64 * 1024

/** The `SETTINGS_QPACK_BLOCKED_STREAMS` both roles advertise, and the most streams they let wait on the encoder stream at once (RFC 9204 §2.1.2). */
internal const val DEFAULT_MAX_BLOCKED_STREAMS: Long = 100

/** A string literal or a field section reached the size limit while decoding; the decoder turns it into [Http3Violation.Fields.FieldSectionTooLarge]. */
internal class FieldSectionOverrun : Exception("field section over the limit")

/**
 * Size an entry contributes to the dynamic table: name + value octets + 32 (RFC 9204 §3.2.1).
 *
 * This is [Utf8.Lenient]'s `size`, which buffer guarantees equals the bytes
 * `writeText(text, Utf8.Lenient)` emits — so the octet count charged here is the same function that
 * produces the string literal's length prefix, on every platform.
 */
@ExperimentalHttpApi
@InternalHttpApi
public fun qpackEntrySize(
    name: String,
    value: String,
): Long = Utf8.Lenient.size(name).toLong() + Utf8.Lenient.size(value).toLong() + QPACK_ENTRY_OVERHEAD

/**
 * Decode [length] bytes at the cursor as a QPACK string, rejecting ill-formed UTF-8 as a typed
 * [DecodeException] attributed to [fieldPath].
 *
 * [Utf8.Strict] is what makes malformed wire input a *codec* error on every platform. `readText`
 * reports it through whatever the host charset decoder raises — a `MalformedInputException` on the
 * JVM, a raw JS `TypeError` (a `Throwable` that is not a Kotlin `Exception`) on JS/wasmJs, nothing at
 * all on the targets that substitute U+FFFD instead — so a hostile peer could either crash the codec
 * with an untyped platform error or slip replacement characters through, depending on where the code
 * happened to be running. Strict raises one common [MalformedTextException] carrying the offset, and
 * rejects atomically: the cursor has not moved when this throws.
 */
internal fun ReadBuffer.readQpackText(
    length: Int,
    fieldPath: String,
): String =
    try {
        readText(length, Utf8.Strict)
    } catch (e: MalformedTextException) {
        val detail =
            when (e) {
                is MalformedTextException.IllFormedBytes -> "ill-formed UTF-8 at byte offset ${e.byteOffset}"
                is MalformedTextException.UnpairedSurrogate -> "unpaired surrogate at UTF-16 index ${e.charIndex}"
            }
        throw DecodeException(
            fieldPath = fieldPath,
            bufferPosition = position(),
            expected = "well-formed UTF-8",
            actual = detail,
            cause = e,
        )
    }
