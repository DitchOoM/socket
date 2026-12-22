package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Fields
import kotlin.time.Duration.Companion.seconds

private const val MAX_DELAY_DIGITS = 9

/**
 * When the response said to ask again (`Retry-After`, RFC 9110 section 10.2.3): [RetryHint.After] for a number of seconds,
 * [RetryHint.Unstated] when the field is absent, is a date or is not a number.
 */
@ExperimentalHttpApi
public fun Fields.retryAfter(): RetryHint {
    for (i in 0 until size) {
        if (!nameIs(i, FieldNames.RetryAfter)) continue
        return valueBytes(i) { b, from, to ->
            var delay = 0L
            var at = from
            while (at < to && at - from < MAX_DELAY_DIGITS && b[at].toInt() in '0'.code..'9'.code) {
                delay = delay * 10 + (b[at] - '0'.code)
                at++
            }
            if (at == from || at != to) RetryHint.Unstated else RetryHint.After(delay.seconds)
        }
    }
    return RetryHint.Unstated
}

/** [Fields.retryAfter] of this head's fields. */
@ExperimentalHttpApi
public fun ResponseHead.retryAfter(): RetryHint = fields.retryAfter()

/** The methods the response's `Allow` field names (RFC 9110 section 10.2.1); empty when it has none. Allocates the list. */
@ExperimentalHttpApi
public fun ResponseHead.allowed(): List<Method> {
    val out = ArrayList<Method>()
    for (i in 0 until fields.size) {
        if (!fields.nameIs(i, FieldNames.Allow)) continue
        for (part in fields.valueText(i).split(',')) {
            val token = part.trim()
            if (Syntax.isToken(token)) out.add(Method(token))
        }
    }
    return out
}

/** The values of every `WWW-Authenticate` field, as text, one entry per field (RFC 9110 section 11.6.1). Allocates the list. */
@ExperimentalHttpApi
public fun ResponseHead.challenges(): List<String> {
    val out = ArrayList<String>()
    for (i in 0 until fields.size) if (fields.nameIs(i, FieldNames.WwwAuthenticate)) out.add(fields.valueText(i))
    return out
}

/** The first `Location` field's value as text, or the empty text when there is none. */
@ExperimentalHttpApi
public fun ResponseHead.location(): String {
    for (i in 0 until fields.size) if (fields.nameIs(i, FieldNames.Location)) return fields.valueText(i)
    return ""
}

/**
 * This head with its fields copied into managed memory: valid after the buffers the response was read from are reused.
 * Allocates; made only where a result keeps a head.
 */
@ExperimentalHttpApi
public fun ResponseHead.copy(): ResponseHead {
    if (fields.size == 0) return ResponseHead(status, version, Fields.Empty)
    val own = FieldList(BufferFactory.managed())
    for (i in 0 until fields.size) own.addBinary(fields.name(i), fields.value(i))
    return ResponseHead(status, version, own)
}
