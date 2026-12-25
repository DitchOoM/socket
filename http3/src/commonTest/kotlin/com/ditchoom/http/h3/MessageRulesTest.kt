package com.ditchoom.http.h3

import com.ditchoom.http.testkit.rules.Judged
import com.ditchoom.http.testkit.rules.MessageJudge
import com.ditchoom.http.testkit.rules.MessageRules
import com.ditchoom.http.testkit.rules.Wire
import kotlin.test.Test
import kotlin.test.assertEquals

/** The h2spec 8.1.2 rows, moved down to the fields: HTTP/3's message rules (RFC 9114 section 4) answer them as the rule table says. */
class MessageRulesTest {
    /** HTTP/3's own answer: the request's section through [Http3MessageRules.request], its data and trailers through the bound and the trailer rules. */
    private fun h3(rules: Http3RulesUnderTest = Http3RulesUnderTest.Real) =
        MessageJudge { section ->
            try {
                val bound = rules.request(sectionOf(section.fields.map { (n, v) -> QpackHeaderField(n, v) }))
                for (chunk in section.data) bound.accept(chunk.length)
                if (section.trailers.isNotEmpty()) rules.trailers(sectionOf(section.trailers.map { (n, v) -> QpackHeaderField(n, v) }))
                bound.end()
                Judged.Accepted
            } catch (e: Http3StreamException) {
                Judged.Malformed
            }
        }

    @Test
    fun theRowsOfRfc9114Section4AreAnsweredAsTheRuleTableSays() {
        assertEquals(emptyList(), MessageRules.failures(Wire.Http3, h3()))
    }

    /**
     * The red proof: an HTTP/3 that took an upper-case field name (here: the section's names lower-cased before the real rules read
     * them, as a decoder that folded case would) fails the table at exactly the row for it, and at no other.
     */
    @Test
    fun aPlantedUpperCaseAcceptanceFailsExactlyTheUpperCaseRow() {
        val planted =
            object : Http3RulesUnderTest {
                override fun request(section: ReceivedSection): BodyBound {
                    val folded =
                        section.asList().map {
                            QpackHeaderField(
                                if (it.name.startsWith(':')) it.name else it.name.lowercase(),
                                it.value,
                            )
                        }
                    return boundOf(Http3MessageRules.request(sectionOf(folded)))
                }
            }
        val failures = MessageRules.failures(Wire.Http3, h3(planted))
        assertEquals(1, failures.size, failures.toString())
        assertEquals(true, failures.single().startsWith("CaseId.H2Spec(H2SpecGroup.Http2, \"8.1.2\", 1):"), failures.single())
    }

    /** The rules a version runs the contract with; a test plants a rule that accepts too much here. */
    internal fun interface Http3RulesUnderTest {
        fun request(section: ReceivedSection): BodyBound

        fun trailers(section: ReceivedSection) = Http3MessageRules.trailers(section)

        companion object {
            val Real = Http3RulesUnderTest { boundOf(Http3MessageRules.request(it)) }
        }
    }
}

private fun boundOf(request: Http3MessageRules.Request): BodyBound =
    when (request) {
        is Http3MessageRules.Request.Plain -> request.bound
        // A CONNECT has no content: its stream is a tunnel (RFC 9114 section 4.4).
        is Http3MessageRules.Request.Connect -> BodyBound.Unbounded
    }
