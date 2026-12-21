package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.testkit.rules.Judged
import com.ditchoom.http.testkit.rules.MessageJudge
import com.ditchoom.http.testkit.rules.MessageRules
import com.ditchoom.http.testkit.rules.Wire
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The h2spec 8.1.2 rows HTTP/1.1 has a meaning for: the request line carries what HTTP/2 sends as `:method`, `:path` and
 * `:authority`, every other field is a header line, and a `:`-led name is not a token (RFC 9110 section 5.6.2).
 */
class MessageRulesTest {
    private val factory = BufferFactory.managed()
    private val requestLine = setOf(":method", ":scheme", ":path", ":authority")

    private val h1 =
        MessageJudge { section ->
            try {
                val fields = FieldList(factory)
                for ((name, value) in section.fields) {
                    when (name) {
                        ":authority" -> fields.add(FieldNames.Host, value)
                        in requestLine -> Unit
                        else -> fields.add(FieldNames.of(name), value)
                    }
                }
                H1Writer.write(RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http11, fields), factory.allocate(1024.bytes))
                Judged.Accepted
            } catch (e: InvalidSyntax) {
                Judged.Malformed
            }
        }

    @Test
    fun theRowsOfRfc9110Section5AreAnsweredAsTheRuleTableSays() {
        assertEquals(emptyList(), MessageRules.failures(Wire.Http1, h1))
    }
}
