@file:OptIn(ExperimentalHttpApi::class, InternalHttpApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// One octet per char (ISO-8859-1), so a char past U+007F is an obs-text octet.
private fun octets(text: String): ReadBuffer {
    val buffer = BufferFactory.Default.allocate(maxOf(1, text.length).bytes)
    for (c in text) buffer.writeByte(c.code.toByte())
    buffer.resetForRead()
    return buffer
}

private fun fieldsOf(vararg pairs: Pair<String, String>): FieldList {
    val list = FieldList(BufferFactory.Default)
    for ((name, value) in pairs) list.add(FieldName(name), value)
    return list
}

/** RFC 9110 §5.1, §5.5, §5.6.2 (grammar), RFC 9113 §8.2.1 and RFC 9114 §4.2 (lower case), the one check for all three versions. */
class FieldRulesTests {
    private fun name(
        text: String,
        case: NameCase,
    ) = FieldRules.checkName(text, case)

    private fun name(
        text: String,
        case: NameCase,
        viaOctets: Boolean,
    ): FieldVerdict {
        val o = octets(text)
        return FieldRules.checkName(o, 0, text.length, case)
    }

    @Test
    fun aTokenNameIsAcceptedInEveryVersion() {
        assertSame(FieldVerdict.Accepted, name("content-type", NameCase.Lower))
        assertSame(FieldVerdict.Accepted, name("content-type", NameCase.Any))
        assertSame(FieldVerdict.Accepted, name("X-Custom!#\$%&'*+-.^_`|~9", NameCase.Any))
    }

    /** RFC 9110 §5.1: names compare without case, so HTTP/1 sends any; RFC 9113 §8.2.1 and RFC 9114 §4.2: HTTP/2 and HTTP/3 send lower case only. */
    @Test
    fun anUpperCaseNameIsRefusedOnlyWhereTheVersionSendsLowerCase() {
        assertSame(FieldVerdict.Accepted, name("Content-Type", NameCase.Any))
        assertEquals(3, assertIs<FieldVerdict.NotLowerCase>(name("abcDef", NameCase.Lower)).at)
        assertEquals(0, assertIs<FieldVerdict.NotLowerCase>(name("Abc", NameCase.Lower)).at)
        assertIs<FieldVerdict.NotLowerCase>(name("Abc", NameCase.Lower, viaOctets = true))
    }

    /** RFC 9110 §5.6.2: a name is a non-empty token. */
    @Test
    fun anEmptyNameOrOneWithANonTokenCharacterIsRefused() {
        assertEquals(0, assertIs<FieldVerdict.NotAToken>(name("", NameCase.Any)).at)
        assertEquals(1, assertIs<FieldVerdict.NotAToken>(name("a b", NameCase.Any)).at)
        assertEquals(2, assertIs<FieldVerdict.NotAToken>(name("ab:", NameCase.Lower)).at)
        assertIs<FieldVerdict.NotAToken>(name("a\u00e9", NameCase.Any))
        assertIs<FieldVerdict.NotAToken>(name("a(b", NameCase.Any, viaOctets = true))
    }

    /** A pseudo-header's name is checked past its `:` (RFC 9113 §8.3, RFC 9114 §4.3): `:` alone is empty. */
    @Test
    fun aPseudoNameIsCheckedPastItsColon() {
        assertSame(FieldVerdict.Accepted, FieldRules.checkName(":path", NameCase.Lower, from = 1))
        assertIs<FieldVerdict.NotAToken>(FieldRules.checkName(":", NameCase.Lower, from = 1))
        assertIs<FieldVerdict.NotLowerCase>(FieldRules.checkName(":Path", NameCase.Lower, from = 1))
    }

    /** RFC 9110 §5.5: HTAB, SP, VCHAR and obs-text; no control, DEL, CR, LF or NUL; no SP or HTAB at either end. */
    @Test
    fun aValueIsHtabSpVcharAndObsTextWithNoSpaceAtTheEnds() {
        assertSame(FieldVerdict.Accepted, FieldRules.checkValue(""))
        assertSame(FieldVerdict.Accepted, FieldRules.checkValue("a b\tc"))
        assertSame(FieldVerdict.Accepted, FieldRules.checkValue(octets("a\u00e9b"), 0, 3))
        assertEquals(1, assertIs<FieldVerdict.ForbiddenOctet>(FieldRules.checkValue("a\nb")).at)
        assertEquals(0, assertIs<FieldVerdict.ForbiddenOctet>(FieldRules.checkValue("\u0000")).at)
        assertEquals(1, assertIs<FieldVerdict.ForbiddenOctet>(FieldRules.checkValue("a\u007fb")).at)
        assertEquals(0, assertIs<FieldVerdict.EdgeSpace>(FieldRules.checkValue(" a")).at)
        assertEquals(1, assertIs<FieldVerdict.EdgeSpace>(FieldRules.checkValue("a\t")).at)
        assertIs<FieldVerdict.EdgeSpace>(FieldRules.checkValue(octets("a "), 0, 2))
        assertIs<FieldVerdict.ForbiddenOctet>(FieldRules.checkValue(octets("a\r"), 0, 2))
    }

    /** A text value is ASCII; the decoded text of a UTF-8 value passes its obs-text (RFC 9114 §10.3). */
    @Test
    fun textPastAsciiIsRefusedUnlessItIsTheDecodedFormOfObsText() {
        assertIs<FieldVerdict.ForbiddenOctet>(FieldRules.checkValue("caf\u00e9"))
        assertSame(FieldVerdict.Accepted, FieldRules.checkDecodedValue("caf\u00e9 \u4e16"))
        assertIs<FieldVerdict.ForbiddenOctet>(FieldRules.checkDecodedValue("a\u0001"))
        assertIs<FieldVerdict.EdgeSpace>(FieldRules.checkDecodedValue("a "))
    }

    /** RFC 9110 §7.6.1 (HTTP/1 may carry them), RFC 9113 §8.2.2, RFC 9114 §4.2: the five names, and TE other than `trailers`. */
    @Test
    fun theFiveConnectionSpecificNamesAndANonTrailersTeAreRefused() {
        for (name in listOf("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")) {
            val fields = fieldsOf(name to "x")
            assertSame(FieldVerdict.ConnectionSpecific, FieldRules.checkConnectionSpecific(fields, 0), name)
            assertTrue(FieldRules.isConnectionSpecificName(FieldName(name)), name)
        }
        assertSame(FieldVerdict.ConnectionSpecific, FieldRules.checkConnectionSpecific(fieldsOf("te" to "gzip"), 0))
        assertSame(FieldVerdict.ConnectionSpecific, FieldRules.checkConnectionSpecific(fieldsOf("te" to "trailers, gzip"), 0))
        assertSame(FieldVerdict.Accepted, FieldRules.checkConnectionSpecific(fieldsOf("te" to "trailers"), 0))
        assertSame(FieldVerdict.Accepted, FieldRules.checkConnectionSpecific(fieldsOf("te" to "Trailers"), 0))
        assertSame(FieldVerdict.Accepted, FieldRules.checkConnectionSpecific(fieldsOf("content-type" to "a"), 0))
        assertSame(FieldVerdict.Accepted, FieldRules.checkConnectionSpecific(fieldsOf("x-unknown" to "a"), 0))
        // The id form, as an HPACK decoder asks it.
        val te = FieldNames.idOf(FieldNames.Te)
        assertSame(FieldVerdict.Accepted, FieldRules.checkConnectionSpecific(te, octets("trailers"), 0, 8))
        assertSame(FieldVerdict.ConnectionSpecific, FieldRules.checkConnectionSpecific(te, octets("gzip"), 0, 4))
        assertSame(FieldVerdict.Accepted, FieldRules.checkConnectionSpecific(-1, octets("gzip"), 0, 4))
    }

    /** A value held as text gets the verdict its octets get, a letter that only looks like one of `trailers` in some case mapping included. */
    @Test
    fun aValueAsTextGetsTheVerdictOfItsOctets() {
        val values =
            listOf(
                "connection" to "x",
                "upgrade" to "h2c",
                "te" to "gzip",
                "te" to "trailers",
                "te" to "TRAILERS",
                "te" to "",
                "x-unknown" to "a",
            )
        for ((name, value) in values) {
            assertSame(
                FieldRules.checkConnectionSpecific(fieldsOf(name to value), 0),
                FieldRules.checkConnectionSpecific(FieldName(name), value),
                "$name: $value",
            )
        }
        assertSame(FieldVerdict.ConnectionSpecific, FieldRules.checkConnectionSpecific(FieldName("te"), "trailer\u017F"))
    }

    /** Case does not matter to the lookup: HTTP/1 receives `Connection`. */
    @Test
    fun aMixedCaseConnectionNameIsStillTheConnectionField() {
        assertTrue(FieldRules.isConnectionSpecificName(FieldName("Keep-Alive")))
    }

    /** The one grammar [FieldList.add] enforces is [FieldRules]: the same offset in the exception. */
    @Test
    fun theFieldListThrowsTheVerdictAsInvalidSyntax() {
        val list = FieldList(BufferFactory.Default)
        val bad = assertFailsWith<InvalidSyntax> { list.add(FieldName("a b"), "x") }
        assertEquals(SyntaxKind.FieldName to 1, bad.kind to bad.offset)
        val value = assertFailsWith<InvalidSyntax> { list.add(FieldName("a"), "x\ny") }
        assertEquals(SyntaxKind.FieldValue to 1, value.kind to value.offset)
        val edge = assertFailsWith<InvalidSyntax> { checkField(FieldName("a"), octets("x "), 0, 2) }
        assertEquals(SyntaxKind.FieldValue to 1, edge.kind to edge.offset)
    }
}

/** RFC 9113 §8.3, RFC 9114 §4.3 (same words), §8.5 / §4.4 (CONNECT). */
class PseudoRulesTests {
    private fun admitAll(
        shape: MessageShape,
        vararg names: String,
    ): PseudoVerdict {
        var seen = PseudoSeen.None
        for (name in names) {
            val p = PseudoRules.pseudoOf(name)
            val v = PseudoRules.admit(shape, p, seen, afterRegular = false)
            if (v !== PseudoVerdict.Accepted) return v
            seen += p
        }
        return PseudoVerdict.Accepted
    }

    @Test
    fun theNamesAreRecognisedFromTextAndOctets() {
        for (p in Pseudo.entries.filter { it != Pseudo.Unknown }) {
            assertEquals(p, PseudoRules.pseudoOf(p.text))
            assertEquals(p, PseudoRules.pseudoOf(octets(p.text), 0, p.text.length))
        }
        assertEquals(Pseudo.Unknown, PseudoRules.pseudoOf(":other"))
        assertEquals(Pseudo.Unknown, PseudoRules.pseudoOf(octets(":statu"), 0, 6))
    }

    /** RFC 9113 §8.3.1 / RFC 9114 §4.3.1 request set; RFC 8441 §4 adds `:protocol`; §8.3.2 / §4.3.2 response `:status`; no pseudo-header in trailers (§8.1 / §4.3). */
    @Test
    fun eachShapeAllowsItsOwnPseudoHeadersOnly() {
        assertSame(PseudoVerdict.Accepted, admitAll(MessageShape.Request, ":method", ":scheme", ":authority", ":path", ":protocol"))
        assertEquals(Pseudo.Status, assertIs<PseudoVerdict.Unexpected>(admitAll(MessageShape.Request, ":status")).pseudo)
        assertSame(PseudoVerdict.Accepted, admitAll(MessageShape.Response, ":status"))
        assertIs<PseudoVerdict.Unexpected>(admitAll(MessageShape.Response, ":method"))
        assertIs<PseudoVerdict.Unexpected>(admitAll(MessageShape.Response, ":other"))
        assertIs<PseudoVerdict.Unexpected>(admitAll(MessageShape.Trailers, ":status"))
        assertIs<PseudoVerdict.Unexpected>(admitAll(MessageShape.Trailers, ":method"))
    }

    /** RFC 9113 §8.3: all pseudo-header fields precede the regular ones; none appears twice. */
    @Test
    fun aPseudoHeaderAfterARegularFieldOrTwiceIsRefused() {
        assertIs<PseudoVerdict.AfterRegularField>(
            PseudoRules.admit(MessageShape.Response, Pseudo.Status, PseudoSeen.None, afterRegular = true),
        )
        assertIs<PseudoVerdict.Duplicate>(admitAll(MessageShape.Request, ":method", ":method"))
        assertIs<PseudoVerdict.Duplicate>(admitAll(MessageShape.Response, ":status", ":status"))
        // What is not allowed is reported before what is out of place.
        assertIs<PseudoVerdict.Unexpected>(PseudoRules.admit(MessageShape.Response, Pseudo.Method, PseudoSeen.None, afterRegular = true))
    }

    /** RFC 9113 §8.3.1 / RFC 9114 §4.3.1: `:method`, `:scheme` and `:path` are mandatory (in that order of report). */
    @Test
    fun aRequestNeedsMethodSchemeAndPath() {
        val none = PseudoSeen.None
        assertEquals(Pseudo.Method, assertIs<PseudoVerdict.Missing>(PseudoRules.checkRequestSet(none, connect = false)).pseudo)
        val m = none + Pseudo.Method
        assertEquals(Pseudo.Scheme, assertIs<PseudoVerdict.Missing>(PseudoRules.checkRequestSet(m, connect = false)).pseudo)
        val ms = m + Pseudo.Scheme
        assertEquals(Pseudo.Path, assertIs<PseudoVerdict.Missing>(PseudoRules.checkRequestSet(ms, connect = false)).pseudo)
        assertSame(PseudoVerdict.Accepted, PseudoRules.checkRequestSet(ms + Pseudo.Path, connect = false))
        // :authority is optional on a request.
        assertSame(PseudoVerdict.Accepted, PseudoRules.checkRequestSet(ms + Pseudo.Path + Pseudo.Authority, connect = false))
    }

    /** RFC 9113 §8.5 / RFC 9114 §4.4: a CONNECT carries `:method` and `:authority` and omits `:scheme` and `:path`. */
    @Test
    fun aPlainConnectNeedsMethodAndAuthorityAndNothingElse() {
        val m = PseudoSeen.None + Pseudo.Method
        assertEquals(Pseudo.Authority, assertIs<PseudoVerdict.Missing>(PseudoRules.checkRequestSet(m, connect = true)).pseudo)
        val ma = m + Pseudo.Authority
        assertSame(PseudoVerdict.Accepted, PseudoRules.checkRequestSet(ma, connect = true))
        assertEquals(
            Pseudo.Scheme,
            assertIs<PseudoVerdict.Unexpected>(PseudoRules.checkRequestSet(ma + Pseudo.Scheme, connect = true)).pseudo,
        )
        assertEquals(Pseudo.Path, assertIs<PseudoVerdict.Unexpected>(PseudoRules.checkRequestSet(ma + Pseudo.Path, connect = true)).pseudo)
    }

    /** RFC 9113 §8.3.1 / RFC 9114 §4.3.1: `:path` is not empty for http and https URIs. */
    @Test
    fun anEmptyPathIsRefusedOnlyForAWebScheme() {
        assertEquals(Pseudo.Path, assertIs<PseudoVerdict.Empty>(PseudoRules.checkPath(pathIsEmpty = true, schemeIsWeb = true)).pseudo)
        assertSame(PseudoVerdict.Accepted, PseudoRules.checkPath(pathIsEmpty = true, schemeIsWeb = false))
        assertSame(PseudoVerdict.Accepted, PseudoRules.checkPath(pathIsEmpty = false, schemeIsWeb = true))
        assertTrue(PseudoRules.isWebScheme("https"))
        assertTrue(PseudoRules.isWebScheme(octets("http"), 0, 4))
        assertTrue(!PseudoRules.isWebScheme("ftp"))
        assertTrue(!PseudoRules.isWebScheme(octets("httpx"), 0, 5))
    }

    /** RFC 9113 §8.3.2 / RFC 9114 §4.3.2: `:status` is three digits. This is the 100..599 range; HTTP/2 further excludes 101 (§8.6). */
    @Test
    fun aStatusIsThreeDigitsFrom100To599() {
        assertEquals(200, code(PseudoRules.statusCode("200")))
        assertEquals(599, code(PseudoRules.statusCode(octets("599"), 0, 3)))
        assertEquals(101, code(PseudoRules.statusCode("101")))
        for (bad in listOf("99", "600", "20", "2000", "+20", "20x", "", "0200", "-10")) {
            assertEquals(-1, code(PseudoRules.statusCode(bad)), bad)
            assertEquals(-1, code(PseudoRules.statusCode(octets(bad), 0, bad.length)), bad)
        }
    }

    private fun code(parse: StatusParse): Int = parse.fold(parsed = { it.code }, malformed = { -1 })
}

/** RFC 9110 §8.6, RFC 9113 §8.1.1, RFC 9114 §4.1.2: the content must equal the declared length. */
class BodyBoundTests {
    private fun declare(
        bound: BodyBound,
        value: String,
    ) = bound.declare(octets(value), 0, value.length)

    private fun exactCount(bound: BodyBound): Long? = bound.fold(none = { null }, exactly = { it }, invalid = { null })

    @Test
    fun noDeclarationHoldsNothing() {
        assertTrue(!BodyBound.None.isExact && !BodyBound.None.isInvalid)
        assertEquals(BodyFit.Fits, BodyBound.None.fitAfter(1L shl 40))
        assertEquals(BodyFit.Fits, BodyBound.None.fitAtEnd(7))
        assertNull(exactCount(BodyBound.None))
        assertIs<ContentLengthMismatch.Unreadable>(BodyBound.Invalid.mismatch(3))
    }

    @Test
    fun anExactBoundFitsUpToItsCountAndIsShortBelowIt() {
        val bound = declare(BodyBound.None, "10")
        assertEquals(10L, exactCount(bound))
        assertTrue(bound.declaresContent && !BodyBound.None.declaresContent && !declare(BodyBound.None, "0").declaresContent)
        val over = assertIs<ContentLengthMismatch.Passed>(bound.mismatch(11))
        assertEquals(10L to 11L, over.declared to over.offered)
        val short = assertIs<ContentLengthMismatch.Short>(bound.mismatch(9))
        assertEquals(10L to 9L, short.declared to short.offered)
        assertEquals(BodyFit.Fits, bound.fitAfter(10))
        assertEquals(BodyFit.Exceeds, bound.fitAfter(11))
        assertEquals(BodyFit.Fits, bound.fitAtEnd(10))
        assertEquals(BodyFit.Short, bound.fitAtEnd(9))
        assertEquals(BodyFit.Exceeds, bound.fitAtEnd(11))
        assertEquals(BodyFit.Fits, declare(BodyBound.None, "0").fitAtEnd(0))
        assertEquals(BodyFit.Short, declare(BodyBound.None, "1").fitAtEnd(0))
    }

    /** RFC 9110 §8.6: several values must agree; a list of equal counts is that count. */
    @Test
    fun valuesThatAgreeAreOneBoundAndValuesThatDisagreeAreInvalid() {
        assertEquals(42L, exactCount(declare(declare(BodyBound.None, "42"), "42")))
        assertEquals(42L, exactCount(declare(BodyBound.None, "42, 42")))
        assertTrue(declare(declare(BodyBound.None, "42"), "43").isInvalid)
        assertTrue(declare(BodyBound.None, "42, 43").isInvalid)
        // Invalid stays invalid whatever follows.
        assertTrue(declare(declare(declare(BodyBound.None, "1"), "2"), "2").isInvalid)
    }

    @Test
    fun aValueThatIsNotACountIsInvalid() {
        for (bad in listOf("", "-1", "+1", "1x", "1 2", "99999999999999999999")) assertTrue(declare(BodyBound.None, bad).isInvalid, bad)
        assertTrue(BodyBound.exactly(-5).isInvalid)
        assertEquals(5L, exactCount(BodyBound.exactly(5)))
    }
}
