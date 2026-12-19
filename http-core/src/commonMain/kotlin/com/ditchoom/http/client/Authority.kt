package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.SyntaxKind
import com.ditchoom.http.isHostValue
import kotlin.jvm.JvmInline

/**
 * The origin's `host[:port]` as every request's Host field carries it (RFC 9110 §7.2).
 *
 * @throws InvalidSyntax when [text] is empty or not `uri-host [":" port]`.
 */
@ExperimentalHttpApi
@JvmInline
public value class Authority(
    public val text: String,
) {
    init {
        if (text.isEmpty() || !isHostValue(text.length) { text[it].code }) throw InvalidSyntax(SyntaxKind.FieldValue, 0)
    }

    override fun toString(): String = text
}
