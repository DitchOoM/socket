@file:OptIn(InternalHttpApi::class)

package com.ditchoom.http.h2

import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.ResponseHead

/** A response's head as HPACK `:status` and fields (RFC 9113 §8.3.2), written into [encoder]'s block. */
internal class ServerHeads(
    private val encoder: HpackEncoder,
) {
    fun encodeResponse(head: ResponseHead) {
        val code = head.status.code
        val exact =
            when (code) {
                200 -> HpackStatic.STATUS_200
                204 -> HpackStatic.STATUS_204
                206 -> HpackStatic.STATUS_206
                304 -> HpackStatic.STATUS_304
                400 -> HpackStatic.STATUS_400
                404 -> HpackStatic.STATUS_404
                500 -> HpackStatic.STATUS_500
                else -> 0
            }
        encoder.pseudo(HpackStatic.STATUS, exact, StatusText.of(code), false)
        val fields = head.fields
        for (i in 0 until fields.size) encoder.field(fields, i)
    }
}

/** The three digits of every status, made once: a response whose status the static table does not name allocates nothing for it. */
internal object StatusText {
    private val texts: Array<String> = Array(500) { (it + 100).toString() }

    fun of(code: Int): String = texts[code - 100]
}

// An upper bound on the HPACK block of a response head: the status, and every field raw with its integers at their longest.
internal fun responseBound(head: ResponseHead): Int = 64 + fieldsBound(head.fields)

// The size of its list by RFC 9113 §6.5.2: `:status` and every field, 32 for each.
internal fun responseList(head: ResponseHead): Long = 42L + fieldsList(head.fields)
