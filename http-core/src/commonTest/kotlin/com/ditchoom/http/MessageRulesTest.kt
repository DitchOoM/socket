package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.testkit.rules.Judged
import com.ditchoom.http.testkit.rules.MessageJudge
import com.ditchoom.http.testkit.rules.MessageRules
import com.ditchoom.http.testkit.rules.MessageSection
import com.ditchoom.http.testkit.rules.Wire
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The h2spec 8.1.2 rows, answered by the rules every version shares ([FieldRules], [PseudoRules], [BodyBound]) alone: HTTP/2 and
 * HTTP/3 call exactly these, so what a request's fields may be is decided here, and each version's own test only proves it asks.
 */
class MessageRulesTest {
    private fun octets(text: String) =
        BufferFactory.managed().allocate(maxOf(1, text.length).bytes).also {
            for (c in text) it.writeByte(c.code.toByte())
            it.resetForRead()
        }

    private val shared =
        MessageJudge { section -> if (malformed(section)) Judged.Malformed else Judged.Accepted }

    private fun malformed(section: MessageSection): Boolean {
        var seen = PseudoSeen.None
        var regular = false
        var declared = BodyBound.None
        for ((name, value) in section.fields) {
            if (name.startsWith(':')) {
                val pseudo = PseudoRules.pseudoOf(name)
                if (PseudoRules.admit(MessageShape.Request, pseudo, seen, regular) !== PseudoVerdict.Accepted) return true
                seen += pseudo
                if (FieldRules.checkValue(value) !== FieldVerdict.Accepted) return true
            } else {
                regular = true
                if (FieldRules.checkName(name, NameCase.Lower) !== FieldVerdict.Accepted) return true
                val buffer = octets(value)
                if (FieldRules.checkValue(buffer, 0, value.length) !== FieldVerdict.Accepted) return true
                val id = FieldNames.idOf(FieldNames.of(name))
                if (FieldRules.checkConnectionSpecific(id, buffer, 0, value.length) !== FieldVerdict.Accepted) return true
                if (FieldNames.idOf(FieldNames.ContentLength) == id) declared = declared.declare(buffer, 0, value.length)
            }
        }
        val method = section.fields.firstOrNull { it.first == ":method" }?.second
        if (PseudoRules.checkRequestSet(seen, method == "CONNECT") !== PseudoVerdict.Accepted) return true
        val path = section.fields.firstOrNull { it.first == ":path" }?.second
        val scheme = section.fields.firstOrNull { it.first == ":scheme" }?.second
        if (path != null &&
            PseudoRules.checkPath(path.isEmpty(), scheme != null && PseudoRules.isWebScheme(scheme)) !== PseudoVerdict.Accepted
        ) {
            return true
        }
        section.trailers?.let { for ((name, _) in it) if (name.startsWith(':')) return true }
        return declared.isInvalid || declared.fitAtEnd(section.data.sumOf { it.length.toLong() }) != BodyFit.Fits
    }

    @Test
    fun theRowsOfRfc9113Section8AreAnsweredAsTheRuleTableSaysByTheSharedRules() {
        assertEquals(emptyList(), MessageRules.failures(Wire.Http2, shared))
    }
}
