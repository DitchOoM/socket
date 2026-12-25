package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.nameIs
import com.ditchoom.http.valueBytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.keptMemory
import com.ditchoom.sansio.Fields

/** Who said in a request how its answer's content may be coded. */
internal sealed interface CodingAsked {
    /** The client, for itself: it unpacks what it asked for. */
    object ByClient : CodingAsked

    /** The application (`Accept-Encoding`, or a `Range` of the content's bytes): it gets the answer as it was sent. */
    object ByApp : CodingAsked
}

/** How the content on the wire differs from what the caller is given. */
internal sealed interface Packing {
    /** Not at all. */
    object None : Packing

    /** gzip (RFC 1952), which the client asked for and unpacks. */
    object Gzip : Packing
}

/**
 * How the content of the answer [code] to [method], with the head's [fields], is packed. Only what the client asked for itself, and only one
 * coding: a second one, or one it does not know, leaves content and head as they came. An answer without content is not packed, whatever its
 * head says (it describes what a GET would have brought).
 */
internal fun packingOf(
    fields: Fields,
    asked: CodingAsked,
    method: Method,
    code: Int,
): Packing {
    if (asked === CodingAsked.ByApp || method == Method.Head || code == NO_CONTENT || code == NOT_MODIFIED) return Packing.None
    var packing: Packing = Packing.None
    var lines = 0
    for (i in 0 until fields.size) {
        if (!fields.nameIs(i, FieldNames.ContentEncoding)) continue
        if (++lines > 1) return Packing.None
        if (fields.valueBytes(i) { b, from, to -> isGzip(b, from, to) }) packing = Packing.Gzip
    }
    return packing
}

/** `gzip`, or `x-gzip`, which means the same (RFC 9110 section 8.4.1.3), without case. */
private fun isGzip(
    b: ReadBuffer,
    from: Int,
    to: Int,
): Boolean = isWord(GZIP, b, from, to) || isWord(X_GZIP, b, from, to)

/** Whether field [index] is `Accept-Encoding: gzip`, as the client says it. */
internal fun Fields.asksForGzipAt(index: Int): Boolean =
    nameIs(index, FieldNames.AcceptEncoding) && valueBytes(index) { b, from, to -> isWord(GZIP, b, from, to) }

private fun isWord(
    word: String,
    b: ReadBuffer,
    from: Int,
    to: Int,
): Boolean {
    if (to - from != word.length) return false
    // per-byte: six bytes at most, of a head that has the field.
    for (i in word.indices) if (word[i].lowercaseChar() != (b[from + i].toInt() and 0xFF).toChar().lowercaseChar()) return false
    return true
}

/** These fields as the caller gets them: of a content it is given unpacked, without the two that describe it packed. */
@OptIn(InternalIoApi::class)
internal fun FieldList.describing(packing: Packing): FieldList {
    if (packing === Packing.None) return this
    val left = FieldList(keptMemory())
    for (i in 0 until size) {
        if (!nameIs(i, FieldNames.ContentEncoding) && !nameIs(i, FieldNames.ContentLength)) left.addBinary(name(i), value(i))
    }
    return left
}

/**
 * The most packed bytes worth reading of a content that may be [most] bytes unpacked: zlib makes what does not shrink larger by less than an
 * eighth. More than that is a content of nothing (empty blocks), which the unpacked bound would never see.
 */
internal fun mostPacked(most: Long): Long = minOf(most + most / 8 + 1024, Int.MAX_VALUE.toLong())

/** What the client asks for. */
internal const val GZIP = "gzip"
private const val X_GZIP = "x-gzip"
private const val NO_CONTENT = 204
private const val NOT_MODIFIED = 304
