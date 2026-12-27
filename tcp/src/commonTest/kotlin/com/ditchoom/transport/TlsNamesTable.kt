@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.address.HostProblem
import com.ditchoom.address.Sni
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.tcp.hostAsAnApplicationGivesIt

/**
 * What a TLS client does with the host it dialled: the name it sends as server_name ([tlsServerName]: RFC 6066 section 3)
 * and the host its certificate check is handed ([certificateHost]: RFC 6125 section 6.4, RFC 9525). Every engine (JSSE,
 * OpenSSL, Network.framework, Node, BoringSSL in quiche) takes both from these two rules, so the rows are the behaviour of
 * all of them for the input they are given. Which certificates are for that host (wildcards, SAN types) is the root module's ServerNamesTable.
 */
internal class TlsNamesTable : ConformanceTable<Names>("tls-names") {
    // A row has no bytes and costs its one step: a rule that scanned the host more than a few times would pass this and fail
    // a long-host row; the long rows are 4 KiB hosts through a Punycode encoder that is linear in the label.
    override val workBudget get() = WorkBudget(base = 16, perByte = 0)

    class Row(
        val id: CaseId.Rfc,
        val host: String,
        val verdict: Names,
        /** Why the stack deliberately does not do what the RFC asks here; the verdict is what it does instead. */
        val notDone: String? = null,
    )

    private fun row(
        rfc: Int,
        section: String,
        rule: String,
        host: String,
        sni: String?,
        certificate: String,
        notDone: String? = null,
    ) = Row(CaseId.Rfc(rfc, section, rule), host, Names(sni, certificate), notDone)

    val rows: List<Row> =
        listOf(
            // RFC 6066 section 3: HostName is a fully qualified DNS name, ASCII, without a trailing dot, and never an IP literal.
            row(6066, "3", "a DNS name is the server name as given", "example.test", "example.test", "example.test"),
            row(6066, "3", "a DNS name keeps its case", "Example.TEST", "example.test", "example.test"),
            row(6066, "3", "a single label is a name", "localhost", "localhost", "localhost"),
            row(6066, "3", "a trailing dot is not part of the name", "example.test.", "example.test", "example.test"),
            row(6066, "3", "only the root dot is dropped", "a.b.example.test.", "a.b.example.test", "a.b.example.test"),
            row(6066, "3", "the root alone names nothing", ".", null, ""),
            row(6066, "3", "an empty host names nothing", "", null, ""),
            row(6066, "3", "dots alone name nothing", "...", null, ""),
            row(6066, "3", "an ASCII digit and dots is an address form", "1.2.3", null, ""),
            row(5890, "2.3.2.1", "digits of another script are no address", "١٢٣.example", "xn--9hbcd.example", "xn--9hbcd.example"),
            row(6066, "3", "an IPv4 literal sends no name", "192.0.2.1", null, "192.0.2.1"),
            row(6066, "3", "an IPv6 literal sends no name", "2001:db8::1", null, "2001:db8::1"),
            row(6066, "3", "a bracketed IPv6 literal sends no name", "[2001:db8::1]", null, "2001:db8::1"),
            row(6066, "3", "an IPv6 literal with a zone sends no name", "2001:db8::1%en0", null, "2001:db8::1"),
            row(6066, "3", "a bracketed IPv6 literal with a zone sends no name", "[2001:db8::1%en0]", null, "2001:db8::1"),
            row(6066, "3", "an IPv4-mapped IPv6 literal sends no name", "::ffff:192.0.2.1", null, "::ffff:192.0.2.1"),
            row(6066, "3", "the unspecified IPv6 address sends no name", "::", null, "::"),
            row(6066, "3", "a zone written URL-encoded (RFC 6874) is still a zone", "2001:db8::1%25en0", null, "2001:db8::1"),
            row(
                6066,
                "3",
                "a name that only starts like an address is a name",
                "192.0.2.1.example.test",
                "192.0.2.1.example.test",
                "192.0.2.1.example.test",
            ),
            row(6066, "3", "a label of hex digits is a name", "cafe.test", "cafe.test", "cafe.test"),
            row(6066, "3", "a name with digits and letters is a name", "a1.b2", "a1.b2", "a1.b2"),
            row(
                6066,
                "3",
                "an inet_aton hexadecimal form is no host",
                "0x7f.1",
                null,
                "",
                notDone =
                    "inet_aton and the WHATWG URL parser read 0x7f.1 as 127.0.0.1, but the stack refuses it as a host: a numeric last " +
                        "label that is no dotted-decimal IPv4 address names nothing, and a caller who means the address writes it dotted",
            ),
            // RFC 5890 / RFC 3492: an internationalised name goes on the wire and into the certificate check as A-labels.
            row(5890, "2.3.2.1", "a U-label is sent as its A-label", "bücher.example", "xn--bcher-kva.example", "xn--bcher-kva.example"),
            row(
                5890,
                "2.3.2.1",
                "an upper-case U-label is lower-cased first",
                "BÜCHER.example",
                "xn--bcher-kva.example",
                "xn--bcher-kva.example",
            ),
            row(
                5890,
                "2.3.2.1",
                "every non-ASCII label is converted",
                "münchen.bücher.example",
                "xn--mnchen-3ya.xn--bcher-kva.example",
                "xn--mnchen-3ya.xn--bcher-kva.example",
            ),
            row(5890, "2.3.2.1", "a label of only non-ASCII characters", "例え.jp", "xn--r8jz45g.jp", "xn--r8jz45g.jp"),
            row(5890, "2.3.2.1", "an A-label is left as it is", "xn--bcher-kva.example", "xn--bcher-kva.example", "xn--bcher-kva.example"),
            row(
                5890,
                "2.3.2.1",
                "ASCII labels beside a U-label are untouched",
                "WWW.münchen.de",
                "www.xn--mnchen-3ya.de",
                "www.xn--mnchen-3ya.de",
            ),
            row(3490, "3.1", "an ideographic full stop separates labels", "例え。jp", "xn--r8jz45g.jp", "xn--r8jz45g.jp"),
            row(3490, "3.1", "a fullwidth full stop separates labels", "bücher．example", "xn--bcher-kva.example", "xn--bcher-kva.example"),
            row(3492, "7.1", "a label with a character beyond the BMP", "a😀b.example", "xn--ab-no82a.example", "xn--ab-no82a.example"),
            row(5890, "2.3.2.1", "a U-label with a trailing dot", "bücher.example.", "xn--bcher-kva.example", "xn--bcher-kva.example"),
            row(
                5891,
                "5.3",
                "UTS #46 compatibility mapping is not applied",
                "ＥＸＡＭＰＬＥ.test",
                "xn--mi7chab1aes7c.test",
                "xn--mi7chab1aes7c.test",
                notDone =
                    "full-width letters would map to ASCII under UTS #46's NFKC step, which needs Unicode normalisation tables " +
                        "the common code does not carry; the label is lower-cased and Punycoded instead, a name the server " +
                        "will not know, so the connect fails closed (the certificate cannot match either)",
            ),
        )

    override val cases: List<Case<Names>> = rows.map { Case(it.id, Script(emptyList()), it.verdict) }

    override fun observe(
        case: Case<Names>,
        steps: List<Step>,
    ): Names {
        val host = rows.first { it.id == case.id }.host
        // No host text names a zone: a row with one is the typed host an application gives (a Host.Literal of an address with its zone).
        val read =
            when (val text = Host.parse(host)) {
                is HostParse.Invalid ->
                    if (text.problem is HostProblem.ZoneInText) {
                        HostParse.Parsed(
                            hostAsAnApplicationGivesIt(host),
                        )
                    } else {
                        text
                    }
                is HostParse.Parsed -> text
            }
        return when (val parsed = read) {
            is HostParse.Parsed ->
                Names(
                    when (val sni = parsed.host.sni) {
                        Sni.None -> null
                        is Sni.Name -> sni.name.ascii
                    },
                    parsed.host.certificateHost,
                )
            // A text that is no host is refused where it is parsed: nothing is sent and nothing is checked.
            is HostParse.Invalid -> Names(null, "")
        }
    }
}

/** What a dial to a host sends and checks: the server_name (null: none is sent) and the host the certificate must name. */
internal data class Names(
    val serverName: String?,
    val certificateHost: String,
)
