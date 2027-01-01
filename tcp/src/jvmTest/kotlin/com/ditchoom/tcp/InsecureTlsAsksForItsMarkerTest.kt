package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertIs

/** Switching the check of a server's certificate off does not compile until the code says that it does so. */
class InsecureTlsAsksForItsMarkerTest {
    private val prelude =
        "package probe\nimport com.ditchoom.tcp.*\nimport com.ditchoom.transport.tls.InsecureTlsApi\nimport com.ditchoom.transport.tls.*\n"

    private val insecure =
        listOf(
            "TlsConfig.Insecure",
            "TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped)",
            "CertificateCheck.VerifiersOnly.of(ServerCertVerifier { ServerCertVerdict.Trusted })",
            "TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped))",
        )

    @Test
    fun withoutTheMarkerItIsAnErrorThatSaysWhatToUseInstead() {
        for (made in insecure) {
            val refused = assertIs<CompileProbe.Result.Refused>(CompileProbe.compile("${prelude}val tls = $made\n"), made)
            assertContains(refused.messages, "switches off the check of the server's certificate")
            assertContains(refused.messages, "TrustedRoots.only")
        }
    }

    @Test
    fun withTheMarkerItCompilesAndSoDoesEveryCheckedOne() {
        for (made in insecure) compiles("@OptIn(InsecureTlsApi::class)\nval tls = $made\n")
        compiles("val tls = TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default)\n")
    }

    /** An app that only asks whether its config checks needs no marker. */
    @Test
    fun whoOnlyReadsNamesTheCheckedCase() {
        compiles("fun checks(tls: TlsConfig) = when (tls.certificateCheck) { is CertificateCheck.Required -> true; else -> false }\n")
    }

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }
}
