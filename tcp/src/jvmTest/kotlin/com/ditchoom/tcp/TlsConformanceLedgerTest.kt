package com.ditchoom.tcp

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The ledger of the JVM TLS tables: every row by id, and the rules that live tests (not rows) stand for on every platform.
 * Our ids ([CaseId.Rfc]), nothing pinned. tlsfuzzer and BoGo do not fit: they send a TLS implementation's server or client
 * crafted handshakes to see which alert it answers, which is the TLS library's behaviour (JSSE, OpenSSL, Security,
 * BoringSSL), not ours; what the stack owns around the library is what these rows hold (the name it hands over, the
 * verdict it types, the end it reports), and the root and quic ledgers hold the rest (`tls-names`, `tls-alpn`, `tls-alerts`).
 *
 * What stays on live tests, by platform: the engines of Linux (OpenSSL), Apple (Network.framework) and Node are not
 * in-memory pairs, so the same inputs run against a real loopback server in common tests (`HostnameCheckTests`,
 * `IpLiteralTlsTests`, `TlsAlpnTests`, `TlsTruncationTests`).
 */
internal class TlsConformanceLedgerTest : LedgerSuite() {
    private val handshake = TlsHandshakeTable()
    private val records = TlsRecordsTable()

    override val tables: List<ConformanceTable<*>> = listOf(handshake, records)

    override val ledger =
        ledger("tls-tcp") {
            for (row in handshake.rows) inProcess("tls-jvm-handshake", row.id)
            for (row in records.rows) inProcess("tls-records", row.id)
            inTests(
                CaseId.Rfc(6066, "3", "a ClientHello to an IP literal carries no server name, on every platform"),
                "IpLiteralTlsTests#aClientHelloToAnIpLiteralCarriesNoServerName",
                "IpLiteralTlsTests#aClientHelloToADnsNameCarriesItAsTheServerName",
            )
            inTests(
                CaseId.Rfc(9525, "6.4", "an IP the certificate names is matched as an IP on every platform"),
                "IpLiteralTlsTests#anIpLiteralTheCertificateNamesIsAcceptedWhenTheNameIsChecked",
                "IpLiteralTlsTests#anIpv6LiteralInBracketsOrWithAZoneIsMatchedOnTheAddressWhenTheNameIsChecked",
                "LinuxIpLiteralNameTests#aCertificateWithoutTheIpIsRefusedForAnIpLiteralAndAcceptedForItsName",
            )
            inTests(
                CaseId.Rfc(5280, "6", "CertificateCheck outcomes on every platform"),
                "HostnameCheckTests#aTrustedChainForAnotherNameIsRefusedWhenTheNameIsChecked",
                "HostnameCheckTests#aTrustedChainForAnotherNameIsAcceptedWhenOnlyTheChainIsChecked",
                "HostnameCheckTests#anUntrustedChainIsRefusedWhenOnlyTheChainIsChecked",
                "HostnameCheckTests#anyChainForAnyNameIsAcceptedWhenNothingIsChecked",
                "HostnameCheckTests#aSessionMadeWithoutTheNameCheckIsNotResumedByOneThatChecksIt",
            )
            inTests(
                CaseId.Rfc(7301, "3.2", "ALPN selection and refusal on every platform"),
                "TlsAlpnTests#serverPicksH2AndTheSocketCarriesBytes",
                "TlsAlpnTests#serverPicksHttp11",
                "TlsAlpnTests#serverWithoutAlpnNegotiatesNone",
                "TlsAlpnTests#noOfferIsReportedAsNotOffered",
                "TlsAlpnTests#serverRefusingEveryOfferedProtocolFailsTyped",
            )
            inTests(
                CaseId.Rfc(8446, "6.1", "a reply cut at every byte is read and then fails unless its close_notify came, on every platform"),
                "TlsTruncationTests#aReplyCutAtAnyByteIsReadAndThenFailsUnlessItsCloseNotifyCame",
                "TlsTruncationTests#theScopedVerbsSayTheSame",
                "TlsTruncationTests#ourCloseBeforeOrAfterTheCutIsNeverACleanEnd",
            )
        }

    @Test
    fun everyJvmRowOfTheHandshakeTableIsOneOfTheRulesItNames() {
        // A table row is an id of ours, never a number alone: a rule says what it holds.
        assertTrue(handshake.rows.all { it.id.rule.length > 20 }, "a row's rule is a sentence")
        assertTrue(records.rows.all { it.id.rule.length > 20 }, "a row's rule is a sentence")
    }
}
