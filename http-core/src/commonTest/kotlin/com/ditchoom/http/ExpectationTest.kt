@file:OptIn(ExperimentalHttpApi::class, InternalHttpApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertSame

/** RFC 9110 section 10.1.1: one classification of `Expect` for HTTP/1.1, /2 and /3. */
class ExpectationTest {
    private fun head(
        version: HttpVersion,
        vararg values: String,
    ): RequestHead {
        val fields = FieldList(BufferFactory.Default)
        for (v in values) fields.add(FieldName("expect"), v)
        return RequestHead(Method.Post, RequestTarget.of("/"), version, fields)
    }

    private fun of(
        version: HttpVersion,
        vararg values: String,
    ) = Expectation.of(head(version, *values))

    @Test
    fun noExpectFieldIsAbsent() = assertSame(Expectation.Absent, of(HttpVersion.Http2))

    @Test
    fun continueIsComparedWithoutCaseInEveryVersion() {
        for (v in listOf(HttpVersion.Http11, HttpVersion.Http2, HttpVersion.Http3)) {
            assertSame(Expectation.Continue, of(v, "100-continue"), "$v")
            assertSame(Expectation.Continue, of(v, "100-Continue "), "$v")
        }
    }

    @Test
    fun aRepeatedOrListedContinueIsStillContinue() {
        assertSame(Expectation.Continue, of(HttpVersion.Http2, "100-continue, 100-continue"))
        assertSame(Expectation.Continue, of(HttpVersion.Http2, "100-continue", "100-continue"))
    }

    @Test
    fun anyOtherExpectationIsUnknown() {
        assertSame(Expectation.Unknown, of(HttpVersion.Http11, "bogus"))
        assertSame(Expectation.Unknown, of(HttpVersion.Http2, "100-continue, bogus"))
        assertSame(Expectation.Unknown, of(HttpVersion.Http2, "100-continue", "x"))
        assertSame(Expectation.Unknown, of(HttpVersion.Http3, "\"100-continue\""))
    }

    @Test
    fun anHttp10ContinueIsIgnored() {
        assertSame(Expectation.Absent, of(HttpVersion.Http10, "100-continue"))
        assertSame(Expectation.Unknown, of(HttpVersion.Http10, "bogus"))
    }
}
