package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.BodyFit
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.testkit.rules.Judged
import com.ditchoom.http.testkit.rules.MessageJudge
import com.ditchoom.http.testkit.rules.MessageRules
import com.ditchoom.http.testkit.rules.MessageSection
import com.ditchoom.http.testkit.rules.Wire
import kotlin.test.Test
import kotlin.test.assertEquals

/** The h2spec 8.1.2 rows, moved down to the fields: HTTP/2's HPACK decoder and request checks answer them as the rule table says. */
class MessageRulesTest {
    /** HTTP/2's own answer: the fields as a literal HPACK block (no indexing, no Huffman) through the decoder a server holds. */
    private val h2 =
        MessageJudge { section ->
            val decoder = HpackDecoder(4096, HeadLimits.Default, BufferFactory.managed())
            val block = literalBlock(section.fields)
            val r = decoder.decode(buffer(block), 0, block.size, HpackDecoder.REQUEST)
            if (r != HpackDecoder.OK || decoder.malformed != HpackDecoder.NO_RULE) return@MessageJudge Judged.Malformed
            val bound =
                try {
                    checkRequest(decoder.fields)
                } catch (e: Exception) {
                    return@MessageJudge Judged.Malformed
                }
            val trailers = section.trailers
            if (trailers.isNotEmpty()) {
                val t = HpackDecoder(4096, HeadLimits.Default, BufferFactory.managed())
                val tb = literalBlock(trailers)
                val tr = t.decode(buffer(tb), 0, tb.size, HpackDecoder.TRAILERS)
                if (tr != HpackDecoder.OK || t.malformed != HpackDecoder.NO_RULE) return@MessageJudge Judged.Malformed
            }
            if (bound.fitAtEnd(section.data.sumOf { it.length.toLong() }) != BodyFit.Fits) Judged.Malformed else Judged.Accepted
        }

    @Test
    fun theRowsOfRfc9113Section8AreAnsweredAsTheRuleTableSays() {
        assertEquals(emptyList(), MessageRules.failures(Wire.Http2, h2))
    }

    private fun literalBlock(fields: List<Pair<String, String>>): ByteArray {
        val out = ArrayList<Byte>()
        for ((name, value) in fields) {
            out += 0
            out += name.length.toByte()
            name.forEach { out += it.code.toByte() }
            out += value.length.toByte()
            value.forEach { out += it.code.toByte() }
        }
        return out.toByteArray()
    }

    @Suppress("unused")
    private fun unused(s: MessageSection) = s
}
