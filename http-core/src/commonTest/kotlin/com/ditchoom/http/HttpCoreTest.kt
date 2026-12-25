package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.outcome.EvidenceReleased
import com.ditchoom.outcome.Evidenced
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.describe
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.FieldIndexOutOfRange
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Limits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class HttpCoreTest {
    private val factory = BufferFactory.managed()

    private fun buf(text: String): ReadBuffer {
        val b = factory.allocate((text.length + 2).bytes)
        b.writeByte('#'.code.toByte())
        b.writeByte('#'.code.toByte())
        for (c in text) b.writeByte(c.code.toByte())
        b.resetForRead()
        b.position(2)
        return b
    }

    @Test
    fun tcharIsExactlyRfc9110sSet() {
        val reference = "!#$%&'*+-.^_`|~0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".map { it.code }.toSet()
        for (octet in 0..255) assertEquals(octet in reference, Syntax.isTchar(octet), "octet $octet")
        for (octet in 0..255) {
            val value = octet == 0x09 || (octet in 0x20..0xFF && octet != 0x7F)
            assertEquals(value, Syntax.isFieldValueOctet(octet), "value octet $octet")
        }
    }

    @Test
    fun everyWellKnownNameIsFoundInAnyCaseAndIsTheSameInstance() {
        for (id in 0 until FieldNames.count) {
            val name = FieldNames.byId(id)
            val mixed = name.text.mapIndexed { i, c -> if (i % 2 == 0) c.uppercaseChar() else c }.joinToString("")
            val b = buf(mixed)
            assertEquals(id, FieldNames.idOf(b, b.position(), b.limit()), mixed)
            assertSame(name.text, FieldNames.of(mixed).text)
        }
        val unknown = buf("x-hosts")
        assertEquals(-1, FieldNames.idOf(unknown, unknown.position(), unknown.limit()))
        assertEquals(FieldName("x-custom"), FieldNames.of("X-Custom"))
        assertFailsWith<InvalidSyntax> { FieldNames.of("a b") }
    }

    @Test
    fun methodsCarryRfc9110sSafetyAndIdempotence() {
        val safe = listOf(Method.Get, Method.Head, Method.Options, Method.Trace)
        val idempotent = safe + listOf(Method.Put, Method.Delete)
        for (m in Method.Registered) {
            assertEquals(m in safe, m.isSafe, "$m safe")
            assertEquals(m in idempotent, m.isIdempotent, "$m idempotent")
        }
        assertEquals(Method.Get, Method("GET"))
        assertTrue(Method("get") != Method.Get, "methods are case-sensitive")
        assertEquals(SyntaxKind.Method, assertFailsWith<InvalidSyntax> { Method("GE T") }.kind)
        assertFailsWith<InvalidSyntax> { Method("") }
    }

    @Test
    fun statusCodesAreThreeDigitsWithAClass() {
        assertEquals(StatusClass.Informational, Status(100).statusClass)
        assertEquals(StatusClass.ServerError, Status(599).statusClass)
        assertEquals(StatusClass.ClientError, Status.RequestHeaderFieldsTooLarge.statusClass)
        assertEquals("Request Header Fields Too Large", Status(431).reasonPhrase)
        assertEquals("", Status(299).reasonPhrase)
        assertTrue(Status.NoContent.forbidsContent && Status.NotModified.forbidsContent && Status.Continue.forbidsContent)
        assertTrue(!Status.Ok.forbidsContent)
        assertEquals(99, assertFailsWith<StatusOutOfRange> { Status(99) }.code)
        assertFailsWith<StatusOutOfRange> { Status(600) }
    }

    @Test
    fun versionsAreTwoDigits() {
        assertEquals(HttpVersion.Http11, HttpVersion.of(1, 1))
        assertEquals("HTTP/1.0", HttpVersion.Http10.toString())
        assertEquals("HTTP/2", HttpVersion.Http2.toString())
        assertFailsWith<VersionOutOfRange> { HttpVersion.of(10, 0) }
    }

    private fun elements(text: String): String {
        val b = buf(text)
        val out = mutableListOf<String>()
        val scan = forEachListElement(b, b.position(), b.limit()) { s, e -> out += latin1Of(b, s, e) }
        return "$scan $out"
    }

    @Test
    fun listsFollowRfc9110Section561() {
        assertEquals("Scan.Complete [foo, bar]", elements("foo,bar"))
        assertEquals("Scan.Complete [foo, bar]", elements("foo ,bar,"))
        assertEquals("Scan.Complete [foo, bar, charlie]", elements("foo , ,bar,charlie"))
        assertEquals("Scan.Complete []", elements(" , , "))
        assertEquals("Scan.Complete [\"a, b\", c]", elements("\"a, b\" , c"))
        assertEquals("Scan.Complete [\"a\\\"b,\" x]", elements("\"a\\\"b,\" x"))
        assertEquals("Scan.Malformed []", elements("\"open"))
        assertEquals("Scan.Malformed [a]", elements("a, b\u0001"))
        val q = buf("\"a\\\"b\"")
        assertEquals("a\"b", unquote(q, q.position(), quotedStringEnd(q, q.position(), q.limit())))
    }

    private fun length(text: String): String {
        val b = buf(text)
        return ContentLength.read(b, b.position(), b.limit()).fold({ "$it" }, { "invalid" })
    }

    @Test
    fun contentLengthIsOneDecimalCount() {
        assertEquals("0", length("0"))
        assertEquals("42", length("42"))
        assertEquals("42", length("0042"))
        assertEquals("42", length("42, 42,42"))
        assertEquals("9223372036854775807", length("9223372036854775807"))
        for (bad in listOf("", " ", "-1", "+1", "1.0", "0x10", "1 2", "42, 43", "42,", "9223372036854775808", "\"4\"")) {
            assertEquals(if (bad == "42,") "42" else "invalid", length(bad), "'$bad'")
        }
    }

    @Test
    fun aFieldListValidatesAndOwnsItsValues() {
        val list = FieldList(factory)
        repeat(200) { list.add(FieldNames.of("x-n$it"), "v".repeat(it % 7 + 1) + it) }
        val bytes = buf("binÿary")
        list.addBinary(FieldNames.ETag, bytes)
        bytes.position(bytes.limit())
        assertEquals(201, list.size)
        for (i in 0 until 200) assertEquals("v".repeat(i % 7 + 1) + i, list.valueText(i))
        assertEquals("binÿary", list.valueText(200))
        assertEquals(1, list.count(FieldNames.of("X-N7")))
        assertEquals(7, list.first(FieldNames.of("x-n7"), { it }, { -1 }))
        assertEquals(-1, list.first(FieldNames.Host, { it }, { -1 }))
        assertFailsWith<FieldIndexOutOfRange> { list.value(201) }
        assertEquals(SyntaxKind.FieldValue, assertFailsWith<InvalidSyntax> { list.add(FieldNames.Host, "é") }.kind)
        assertFailsWith<InvalidSyntax> { list.add(FieldNames.Host, "a\tb ") }
        assertFailsWith<InvalidSyntax> { list.addBinary(FieldNames.Host, buf("a\u0000")) }
        list.add(FieldNames.Accept, "")
        assertEquals("", list.valueText(201))
    }

    @Test
    fun targetFormsDependOnTheMethod() {
        assertEquals(TargetForm.Origin, TargetForm.of(Method.Get, RequestTarget("/a?b=c%20d")))
        assertEquals(TargetForm.Absolute, TargetForm.of(Method.Get, RequestTarget("https://h:8443/x")))
        assertEquals(TargetForm.Authority, TargetForm.of(Method.Connect, RequestTarget("h.example:443")))
        assertEquals(TargetForm.Authority, TargetForm.of(Method.Connect, RequestTarget("[2001:db8::1]:443")))
        assertEquals(TargetForm.Asterisk, TargetForm.of(Method.Options, RequestTarget.Asterisk))
        for ((method, target) in listOf(
            Method.Get to "*",
            Method.Connect to "/x",
            Method.Connect to "h",
            Method.Connect to "u@h:1",
            Method.Get to "1h:x",
            Method.Get to "h:",
        )) {
            assertFailsWith<InvalidSyntax>("$method $target") { TargetForm.of(method, RequestTarget(target)) }
        }
    }

    @Test
    fun headLimitsNarrowToTheSessionsMessageBound() {
        assertEquals((64 shl 10).bytes, HeadLimits.Default.maxHeadBytes)
        assertEquals(1000.bytes, HeadLimits.Default.within(Limits.Default.withMaxMessageBytes(1000.bytes)).maxHeadBytes)
        assertSame(HeadLimits.Default, HeadLimits.Default.within(Limits.Default))
    }

    /** Compile tests: each `when` is an expression with no `else`. */
    private fun later(why: HttpUnavailable): String =
        when (why) {
            is NotProcessed -> "not processed ${why.code.describe()}"
            is Later -> "${why.status} ${why.hint}"
            is NeitherConnected -> "neither ${why.http3} nor ${why.tcp}"
            is Silent -> "silent ${why.wait}"
        }

    private fun never(why: HttpRejected): String =
        when (why) {
            is Refused -> "refused ${why.status}"
            is HeadTooLarge -> "head ${why.asked} > ${why.allowed}"
            is ResponseTooLarge -> "content > ${why.allowed.inWholeBytes}"
            is Undecodable -> "${why.cause}"
            is Unsupported -> "${why.version}"
            is FieldNotAllowed -> "field ${why.name.text}"
            is LengthMismatch -> "length ${why.declared} != ${why.sent}"
            ExtendedConnectNotEnabled -> "extended CONNECT not enabled"
            UnreadableContentLength -> "unreadable content-length"
            is StatusNotAllowedHere -> "status ${why.status}"
            is BadUrl -> "url ${why.problem}"
            is NoCodecFor -> "codec ${why.type}"
            is TooManyInterimHeads -> "interims > ${why.limit}"
        }

    @Test
    fun failuresLandInOutcomesGroupsAndBranchExhaustively() {
        fun text(f: Failure): String =
            when (f) {
                is Unavailable -> "later: ${if (f is HttpUnavailable) later(f) else "another's"}"
                is Rejected -> "never: ${if (f is HttpRejected) never(f) else "another's"}"
                is End -> "ended: $f"
            }
        assertEquals("later: not processed NONE", text(NotProcessed(EndCode.None)))
        assertEquals("later: 503 After(2s)", text(Later(Status.ServiceUnavailable, RetryHint.After(2.seconds), Evidence.None)))
        assertEquals("never: refused 404", text(Refused(Status.NotFound, Evidence.None)))
        assertEquals("never: head 9 > 8", text(HeadTooLarge(HttpLimit.HeadBytes, 9, 8)))
        assertEquals("never: content > 8", text(ResponseTooLarge(8.bytes, Evidence.None)))
        assertEquals("never: interims > 100", text(TooManyInterimHeads(100)))
        assertEquals("never: HTTP/1.0", text(Unsupported(HttpVersion.Http10)))
        assertEquals("never: extended CONNECT not enabled", text(ExtendedConnectNotEnabled))
        val refused = IllegalArgumentException("not JSON")
        assertEquals("never: $refused", text(Undecodable.WrongFormat(refused, Evidence.None)))
        assertEquals("ended: ${End.WeFinished}", text(End.WeFinished))
        assertEquals("Not Found(0x194)", Status.NotFound.describe())
    }

    /** An error body is lent to the block that handles the failure, like any evidence; a copy outlives it. */
    @Test
    fun anErrorBodyIsLentToTheHandlingBlock() {
        val budget = EvidenceBudget()
        for (make in listOf<(Evidence) -> Failure>(
            { Refused(Status.NotFound, it) },
            { Later(Status.ServiceUnavailable, RetryHint.Unstated, it) },
            { Undecodable.WrongFormat(IllegalArgumentException("bad"), it) },
        )) {
            val failed: Outcome<Unit> = Outcome.failed(make(budget.capture(4, 4) { 'a'.code.toByte() }))
            assertEquals(budget.limits.totalBytes - 4, budget.remaining())
            var lent = Evidence.None
            val kept =
                failed.getOrElse {
                    lent = (it as Evidenced).evidence
                    lent.copy()
                } as Evidence
            assertEquals("aaaa", kept.decodeToString())
            assertFailsWith<EvidenceReleased> { lent.decodeToString() }
            assertEquals(budget.limits.totalBytes, budget.remaining())
        }
    }

    @Test
    fun contentCodingsAreTokensComparedWithoutCase() {
        assertSame(ContentCoding.Gzip.token, ContentCoding.of("GZip").token)
        assertEquals("x-custom", ContentCoding.of("X-Custom").token)
        assertFailsWith<InvalidSyntax> { ContentCoding.of("g zip") }
    }
}
