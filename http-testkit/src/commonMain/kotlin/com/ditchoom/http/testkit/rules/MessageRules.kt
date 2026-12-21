package com.ditchoom.http.testkit.rules

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup

/** What a version's rules made of a request: it took it, or called it malformed (a stream error in HTTP/2 and HTTP/3, a 400 in HTTP/1.1). */
public enum class Judged { Accepted, Malformed }

/** What a version says of a row: one of the two verdicts, or nothing where the row has no meaning in it (a pseudo-header set is not an HTTP/1.1 notion). */
public enum class Said {
    Accepted,
    Malformed,
    Meaningless,
}

/** The HTTP versions that run the table. */
public enum class Wire { Http1, Http2, Http3 }

/**
 * A request as the rules see it, whichever version carries it: its [fields] in wire order (pseudo-header fields are the `:`-led names,
 * as HTTP/2 and HTTP/3 send them), the [data] chunks that followed (their sizes are what the message length is held to) and the
 * [trailers] a last field section carried, if any.
 */
public class MessageSection(
    public val fields: List<Pair<String, String>>,
    public val data: List<String> = emptyList(),
    /** The fields of the last field section, or none: a message with no trailers is the same as one with an empty trailer section. */
    public val trailers: List<Pair<String, String>> = emptyList(),
) {
    override fun toString(): String = "MessageSection($fields, data=$data, trailers=$trailers)"
}

/** One rule of RFC 9113 section 8 (and the same words in RFC 9114 section 4), named by the h2spec case that tests it. */
public class RuleCase(
    public val id: CaseId.H2Spec,
    public val section: MessageSection,
    /** HTTP/2 and HTTP/3 say the same of every row. */
    public val h2h3: Judged,
    /** What HTTP/1.1 says of the same fields. */
    public val h1: Said,
) {
    /** What [wire] must answer. */
    public fun expected(wire: Wire): Said =
        if (wire == Wire.Http1) {
            h1
        } else if (h2h3 == Judged.Accepted) {
            Said.Accepted
        } else {
            Said.Malformed
        }
}

/** What every version answers about a request's fields, the same words in every version's own rules. */
public fun interface MessageJudge {
    public fun judge(section: MessageSection): Judged
}

/**
 * The rules h2spec's server run tests at the level of a request's fields and body length, moved down from the HTTP/2 wire table
 * (`ServerConformanceTest`) so HTTP/1.1, HTTP/2 and HTTP/3 each answer them with their own code: [failures] of a version's [MessageJudge] is
 * empty when it agrees with every row.
 */
public object MessageRules {
    private val base = listOf(":method" to "GET", ":scheme" to "https", ":path" to "/", ":authority" to "h")

    private fun http(
        section: String,
        number: Int,
    ) = CaseId.H2Spec(H2SpecGroup.Http2, section, number)

    private fun generic(
        section: String,
        number: Int,
    ) = CaseId.H2Spec(H2SpecGroup.Generic, section, number)

    private fun bad(
        id: CaseId.H2Spec,
        section: MessageSection,
        h1: Said = Said.Meaningless,
    ) = RuleCase(id, section, Judged.Malformed, h1)

    private fun fine(
        id: CaseId.H2Spec,
        section: MessageSection,
    ) = RuleCase(id, section, Judged.Accepted, Said.Meaningless)

    private fun without(vararg names: String) = base.filter { it.first !in names }

    /** Every row, in h2spec's order. */
    public val cases: List<RuleCase> =
        listOf(
            // 8.1.2: a field name is lower case on the wire; HTTP/1.1 compares names without case
            bad(http("8.1.2", 1), MessageSection(base + ("X-Upper" to "1")), h1 = Said.Accepted),
            // 8.1.2.1: pseudo-header fields: only the request's, only before the regular fields, none that is unknown
            bad(http("8.1.2.1", 1), MessageSection(base + (":foo" to "1")), h1 = Said.Malformed),
            bad(http("8.1.2.1", 2), MessageSection(base + (":status" to "200")), h1 = Said.Malformed),
            bad(http("8.1.2.1", 3), MessageSection(base, data = listOf("x"), trailers = listOf(":method" to "GET"))),
            bad(
                http("8.1.2.1", 4),
                MessageSection(
                    listOf(
                        ":method" to "GET",
                        ":scheme" to "https",
                        "x" to "1",
                        ":path" to "/",
                        ":authority" to "h",
                    ),
                ),
            ),
            // 8.1.2.2: a field that belongs to the connection is not sent; HTTP/1.1 sends them
            bad(http("8.1.2.2", 1), MessageSection(base + ("connection" to "keep-alive")), h1 = Said.Accepted),
            bad(http("8.1.2.2", 2), MessageSection(base + ("te" to "trailers, deflate")), h1 = Said.Accepted),
            // 8.1.2.3: the request's pseudo-header set: the three, each once, :path not empty
            bad(http("8.1.2.3", 1), MessageSection(listOf(":method" to "GET", ":scheme" to "https", ":path" to "", ":authority" to "h"))),
            bad(http("8.1.2.3", 2), MessageSection(without(":method"))),
            bad(http("8.1.2.3", 3), MessageSection(without(":scheme"))),
            bad(http("8.1.2.3", 4), MessageSection(without(":path"))),
            bad(http("8.1.2.3", 5), MessageSection(listOf(":method" to "GET") + base)),
            bad(http("8.1.2.3", 6), MessageSection(listOf(":scheme" to "https") + base)),
            bad(http("8.1.2.3", 7), MessageSection(listOf(":path" to "/") + base)),
            // 8.1.2.6: the content length it declares is the content length it has
            bad(http("8.1.2.6", 1), MessageSection(base + ("content-length" to "1"), data = listOf("123456789"))),
            bad(http("8.1.2.6", 2), MessageSection(base + ("content-length" to "4"), data = listOf("12", "345"))),
            // generic 4: whole requests that are well formed: by method, with a body, with trailers
            fine(generic("4", 1), MessageSection(base)),
            fine(generic("4", 2), MessageSection(listOf(":method" to "HEAD") + without(":method"))),
            fine(generic("4", 3), MessageSection(listOf(":method" to "POST") + without(":method"), data = listOf("ok"))),
            fine(
                generic("4", 4),
                MessageSection(listOf(":method" to "POST") + without(":method"), data = listOf("ok"), trailers = listOf("x" to "1")),
            ),
        )

    /** The rows [judge] disagrees with for [wire], each as one line naming the case; empty when it agrees with all. */
    public fun failures(
        wire: Wire,
        judge: MessageJudge,
    ): List<String> {
        val out = ArrayList<String>()
        for (case in cases) {
            val expected = case.expected(wire)
            if (expected == Said.Meaningless) continue
            val got =
                try {
                    judge.judge(case.section)
                } catch (e: Throwable) {
                    out += "${case.id.source}: $wire threw $e (wanted $expected)"
                    continue
                }
            if (got.name != expected.name) out += "${case.id.source}: $wire said $got, the rule says $expected: ${case.section}"
        }
        return out
    }
}
