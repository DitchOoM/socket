package com.ditchoom.http

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.script

/**
 * Our own rows for host forms that two parsers read differently, the cases web-platform-tests has only in part. A row is what we make.
 */
internal class UrlHostFormsTableTest : ConformanceTable<UrlVerdict>("url-host-forms") {
    private class Row(
        val name: String,
        val input: String,
        val verdict: UrlVerdict,
    )

    private fun accepts(authority: String) = UrlVerdict.Accepts(authority, "/")

    private fun refuses(why: Why) = UrlVerdict.Refuses(why)

    private val rows =
        listOf(
            Row("host form 1", "http://010.0.0.1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("host form 2", "http://077.0.0.1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("four digits in an octet", "http://0177.0.0.1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("host form 3", "http://[::ffff:010.0.0.1]/", refuses(Why.NonDottedDecimalIpv4)),
            Row("host form 4", "http://127.0.0.0x1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("host form 5", "http://0x7f.0.0.0x1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("host form 6", "http://0x7f000001/", refuses(Why.NonDottedDecimalIpv4)),
            Row("hex first octet then digits", "http://0x7f.0.0.1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("short form", "http://127.1/", refuses(Why.NonDottedDecimalIpv4)),
            Row("one decimal number", "http://2130706433/", refuses(Why.NonDottedDecimalIpv4)),
            Row("one octal number", "http://017700000001/", refuses(Why.NonDottedDecimalIpv4)),
            Row("host form 7", "http://[fe80::1%25eth0]/", refuses(Why.ZoneInHost)),
            Row("one trailing dot", "http://example.com./", accepts("example.com")),
            Row("two trailing dots", "http://example.com../", refuses(Why.TrailingDots)),
            Row("userinfo hides the host", "http://example.com@evil.test/", refuses(Why.UserInfo)),
            Row("userinfo with a colon and a slash", "http://good.test:80@evil.test/", refuses(Why.UserInfo)),
            Row("backslash ends the host in browsers", "http://evil.test\\@good.test/", refuses(Why.Backslash)),
            Row("tab inside the host", "http://good.te\tst/", refuses(Why.Whitespace)),
            Row("newline inside the scheme", "ht\ntp://good.test/", refuses(Why.Whitespace)),
            Row("percent-encoded dot", "http://good%2etest/", refuses(Why.PercentInHost)),
            Row("fullwidth dot", "http://good\uFF0Etest/", accepts("good.test")),
            Row("ideographic full stop", "http://good\u3002test/", accepts("good.test")),
            // RFC 3986 section 3.2.3: a colon with no port is no port.
            Row("empty port", "http://good.test:/", accepts("good.test")),
            Row("port zero", "http://good.test:0/", refuses(Why.PortZero)),
            Row("port with a sign", "http://good.test:+80/", refuses(Why.PortNotDecimal)),
        )

    private val byId: Map<CaseId, Row> = rows.associateBy { CaseId.Rfc(3986, "url-host-forms", it.name) }

    override val cases: List<Case<UrlVerdict>> = rows.map { Case(CaseId.Rfc(3986, "url-host-forms", it.name), script { }, it.verdict) }

    override fun observe(
        case: Case<UrlVerdict>,
        steps: List<Step>,
    ): UrlVerdict = Url.parse(byId.getValue(case.id).input).verdict(case.verdict)
}
