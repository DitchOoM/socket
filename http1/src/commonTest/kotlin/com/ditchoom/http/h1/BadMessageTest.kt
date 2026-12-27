package com.ditchoom.http.h1

import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.http.testkit.rules.BadMessageRows
import com.ditchoom.http.testkit.rules.RfcSections
import com.ditchoom.http.testkit.rules.Wire
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every rule of HTTP/1.1 has a code and a place that exists in the RFC it names, a path that is written out, and the rules that are a
 * shared [com.ditchoom.http.BadMessage] kind give the kind the table says.
 */
class BadMessageTest {
    /** The path of every rule, written out: not the class name, which a shrinker shortens. A new rule is a compile error until it is here. */
    private fun pathOf(rule: H1Violation): String =
        when (rule) {
            H1Violation.Line.BareLf -> "Http1/Line/BareLf"
            H1Violation.Line.BareCr -> "Http1/Line/BareCr"
            H1Violation.StartLine.InvalidRequestLine -> "Http1/StartLine/InvalidRequestLine"
            H1Violation.StartLine.InvalidMethod -> "Http1/StartLine/InvalidMethod"
            H1Violation.StartLine.InvalidTarget -> "Http1/StartLine/InvalidTarget"
            H1Violation.StartLine.InvalidVersion -> "Http1/StartLine/InvalidVersion"
            H1Violation.StartLine.UnsupportedVersion -> "Http1/StartLine/UnsupportedVersion"
            H1Violation.StartLine.InvalidStatusLine -> "Http1/StartLine/InvalidStatusLine"
            H1Violation.Field.WhitespaceBeforeFirstField -> "Http1/Field/WhitespaceBeforeFirstField"
            H1Violation.Field.ObsFold -> "Http1/Field/ObsFold"
            H1Violation.Field.InvalidFieldName -> "Http1/Field/InvalidFieldName"
            H1Violation.Field.WhitespaceBeforeColon -> "Http1/Field/WhitespaceBeforeColon"
            H1Violation.Field.InvalidFieldValue -> "Http1/Field/InvalidFieldValue"
            H1Violation.Host.MissingHost -> "Http1/Host/MissingHost"
            H1Violation.Host.DuplicateHost -> "Http1/Host/DuplicateHost"
            H1Violation.Host.InvalidHost -> "Http1/Host/InvalidHost"
            H1Violation.Framing.InvalidContentLength -> "Http1/Framing/InvalidContentLength"
            H1Violation.Framing.ContentLengthWithTransferEncoding -> "Http1/Framing/ContentLengthWithTransferEncoding"
            H1Violation.Framing.TransferEncodingInHttp10 -> "Http1/Framing/TransferEncodingInHttp10"
            H1Violation.Framing.InvalidTransferEncoding -> "Http1/Framing/InvalidTransferEncoding"
            H1Violation.Framing.ChunkedTwice -> "Http1/Framing/ChunkedTwice"
            H1Violation.Framing.ChunkedNotFinal -> "Http1/Framing/ChunkedNotFinal"
            H1Violation.Framing.ContentOnConnect -> "Http1/Framing/ContentOnConnect"
            H1Violation.Framing.UnsupportedTransferCoding -> "Http1/Framing/UnsupportedTransferCoding"
            H1Violation.Chunk.InvalidChunkSize -> "Http1/Chunk/InvalidChunkSize"
            H1Violation.Chunk.InvalidChunkExtension -> "Http1/Chunk/InvalidChunkExtension"
            H1Violation.Chunk.MissingChunkDataEnd -> "Http1/Chunk/MissingChunkDataEnd"
            H1Violation.Response.UnexpectedResponse -> "Http1/Response/UnexpectedResponse"
            H1Violation.Response.UnrequestedSwitch -> "Http1/Response/UnrequestedSwitch"
        }

    /** The number of rules `pathOf` names: raised with it, so a rule that is in the `when` and not in [violations] is seen. */
    private val rules = 29

    @Test
    fun everyRuleIsInTheListOfRulesAndNamedOnce() {
        assertEquals(rules, violations.size)
        assertEquals(rules, violations.map { pathOf(it) }.toSet().size)
    }

    @Test
    fun everyRuleHasACodeAndAPlaceThatExistsInItsRfc() {
        for (rule in violations) {
            val path = pathOf(rule)
            assertEquals(path, rule.path, "the path is the one written out")
            assertTrue(rule.code.wire in 100..599, "$path: the code is a status, not ${rule.code}")
            assertTrue(rule.code.name.isNotBlank() && rule.code.name != "RAW", "$path: the code is named")
            assertEquals(emptyList(), RfcSections.problems(rule.spec.text), "$path: ${rule.spec}")
        }
    }

    /**
     * Every rule, with the status a server answers and the place in its document that says so, written out: a change to either shows in a
     * review of this table, which the existence check of [RfcSections] alone cannot do. The table says what the rules say today; where a
     * place or a code is in doubt the RFC text decides, and this table is changed with it.
     */
    private val pins: Map<String, String> =
        mapOf(
            "Http1/Line/BareLf" to "400 RFC 9112 section 2.2",
            "Http1/Line/BareCr" to "400 RFC 9112 section 2.2",
            "Http1/StartLine/InvalidRequestLine" to "400 RFC 9112 section 3",
            "Http1/StartLine/InvalidMethod" to "400 RFC 9112 section 3.1",
            "Http1/StartLine/InvalidTarget" to "400 RFC 9112 section 3.2",
            "Http1/StartLine/InvalidVersion" to "400 RFC 9112 section 2.3",
            "Http1/StartLine/UnsupportedVersion" to "505 RFC 9110 section 15.6.6",
            "Http1/StartLine/InvalidStatusLine" to "502 RFC 9112 section 4",
            "Http1/Field/WhitespaceBeforeFirstField" to "400 RFC 9112 section 2.2",
            "Http1/Field/ObsFold" to "400 RFC 9112 section 5.2",
            "Http1/Field/InvalidFieldName" to "400 RFC 9112 section 5.1",
            "Http1/Field/WhitespaceBeforeColon" to "400 RFC 9112 section 5.1",
            "Http1/Field/InvalidFieldValue" to "400 RFC 9110 section 5.5",
            "Http1/Host/MissingHost" to "400 RFC 9112 section 3.2",
            "Http1/Host/DuplicateHost" to "400 RFC 9112 section 3.2",
            "Http1/Host/InvalidHost" to "400 RFC 9112 section 3.2",
            "Http1/Framing/InvalidContentLength" to "400 RFC 9112 section 6.3",
            "Http1/Framing/ContentLengthWithTransferEncoding" to "400 RFC 9112 section 6.3",
            "Http1/Framing/TransferEncodingInHttp10" to "400 RFC 9112 section 6.1",
            "Http1/Framing/InvalidTransferEncoding" to "400 RFC 9112 section 6.1",
            "Http1/Framing/ChunkedTwice" to "400 RFC 9112 section 6.1",
            "Http1/Framing/ChunkedNotFinal" to "400 RFC 9112 section 6.3",
            "Http1/Framing/ContentOnConnect" to "400 RFC 9110 section 9.3.6",
            "Http1/Framing/UnsupportedTransferCoding" to "501 RFC 9112 section 6.1",
            "Http1/Chunk/InvalidChunkSize" to "400 RFC 9112 section 7.1",
            "Http1/Chunk/InvalidChunkExtension" to "400 RFC 9112 section 7.1.1",
            "Http1/Chunk/MissingChunkDataEnd" to "400 RFC 9112 section 7.1",
            "Http1/Response/UnexpectedResponse" to "502 RFC 9112 section 9.3",
            "Http1/Response/UnrequestedSwitch" to "502 RFC 9110 section 15.2.2",
        )

    @Test
    fun everyRuleAnswersTheStatusAndNamesThePlaceThePinsSay() {
        assertEquals(violations.map { pathOf(it) }.toSet(), pins.keys)
        for (rule in violations) assertEquals(pins[rule.path], "${rule.code.wire} ${rule.spec.text}", rule.path)
    }

    private fun request(text: String): End.Violated? {
        val data = bytes(text)
        return RequestParser(HeadLimits.Default).parse(offer(data), more = { null }, head = { null }, failed = { it as? End.Violated })
    }

    private fun response(text: String): End.Violated? {
        val data = bytes(text)
        return ResponseParser(HeadLimits.Default).parse(
            offer(data),
            Method.Get,
            more = { null },
            head = { null },
            failed = { it as? End.Violated },
        )
    }

    @Test
    fun theSameMistakeIsTheSameKindAsInTheOtherVersions() {
        val head = "POST / HTTP/1.1\r\nHost: h\r\n"
        val failures =
            BadMessageRows.failures(Wire.Http1) { row ->
                when (row.id) {
                    "contentLengthNotANumber" -> request("${head}Content-Length: abc\r\n\r\n")
                    "contentLengthNegative" -> request("${head}Content-Length: -1\r\n\r\n")
                    "contentLengthTwiceDiffering" -> request("${head}Content-Length: 5\r\nContent-Length: 6\r\n\r\n")
                    "contentLengthWithTransferEncoding" -> request("${head}Content-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n")
                    "chunkedTwice" -> request("${head}Transfer-Encoding: chunked, chunked\r\n\r\n")
                    "chunkedNotFinal" -> request("${head}Transfer-Encoding: chunked, gzip\r\n\r\n")
                    "transferEncodingNotAList" -> request("${head}Transfer-Encoding: (\r\n\r\n")
                    "statusMissing" -> response("HTTP/1.1 OK\r\n\r\n")
                    "statusNotANumber" -> response("HTTP/1.1 2OO OK\r\n\r\n")
                    "statusOutOfRange" -> response("HTTP/1.1 600 OK\r\n\r\n")
                    "hostMissing" -> request("GET / HTTP/1.1\r\n\r\n")
                    "hostInvalid" -> request("GET / HTTP/1.1\r\nHost: user@h\r\n\r\n")
                    "hostTwice" -> request("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n")
                    "hostEmpty" -> request("GET / HTTP/1.1\r\nHost:\r\n\r\n")
                    "hostBlank" -> request("GET / HTTP/1.1\r\nHost:  \t \r\n\r\n")
                    "hostPortOnly" -> request("GET / HTTP/1.1\r\nHost: :8080\r\n\r\n")
                    "optionsStarEmptyHost" -> request("OPTIONS * HTTP/1.1\r\nHost:\r\n\r\n")
                    "fieldNameWithASpace" -> request("${head}x y: 1\r\n\r\n")
                    "fieldValueWithNul" -> request("${head}X: a\u0000b\r\n\r\n")
                    "foldedLine" -> request("${head}X: a\r\n b\r\n\r\n")
                    else -> error("row ${row.id} runs in HTTP/1.1 but this test does not send it")
                }
            }
        assertEquals(emptyList(), failures)
    }

    // A target whose own host is empty is no target at all in HTTP/1.1 (a port alone reads as no host): 400 as InvalidTarget, which is no shared kind.
    @Test
    fun aTargetWhoseHostIsEmptyIsRefused() {
        assertEquals(H1Violation.StartLine.InvalidTarget, request("GET http://:8080/ HTTP/1.1\r\nHost: h\r\n\r\n"))
        assertEquals(H1Violation.StartLine.InvalidTarget, request("CONNECT :8080 HTTP/1.1\r\nHost: h:8080\r\n\r\n"))
        assertEquals(H1Violation.StartLine.InvalidTarget, request("CONNECT h: HTTP/1.1\r\nHost: h\r\n\r\n"))
    }
}
