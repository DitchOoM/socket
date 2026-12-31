package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertIs

/** The combinations of a [com.ditchoom.transport.tls.CertificateCheck] that mean nothing, or less than they look, are refused by the compiler. */
class WrongCertificateChecksDoNotCompileTest {
    private val prelude =
        "package probe\nimport com.ditchoom.address.*\nimport com.ditchoom.buffer.ReadBuffer\nimport com.ditchoom.tcp.*\n" +
            "import com.ditchoom.transport.*\nimport com.ditchoom.transport.tls.*\n"

    /** Each with a part of what the compiler says, so that none is refused for a slip in the example. */
    private val wrong =
        mapOf(
            "fun f(p: KeyPins.AnyOf, r: TrustedRoots) = CertificateCheck.PinnedKey.of(p).withRoots(r)" to "withRoots",
            "val f = CertificateCheck.PinnedKey.of(KeyPins.None)" to "KeyPins.None",
            "@OptIn(InsecureTlsApi::class) val f = CertificateCheck.VerifiersOnly.of()" to "first",
            "fun f(v: ServerCertVerifier) = CertificateCheck.VerifiersOnly.of(v)" to "switches off the check",
            "fun f(h: CertificateHash) = CertificateCheck.PinnedKey.of(KeyPins.of(h))" to "KeyPin",
            "fun f(k: KeyPin) = CertificateCheck.ShortLivedCertificate.of(k)" to "CertificateHash",
            "val f = TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped)" to "switches off the check",
            "val f = CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)" to "switches off the check",
            "fun f(pem: ReadBuffer) = CertificateCheck.Required.Default.withRoots(TrustedRoots.only(pem))" to "TrustedRoots",
            "val f = ClientAuth.Required(CertificateCheck.Required.Default)" to "CertificateCheck.Required",
            "class Fingerprint\nval f = TlsConfig.Default.withCertificateCheck(Fingerprint())" to "CertificateCheck",
            "suspend fun f(to: Dial) = connectTcp(to) { }" to "tls",
            "suspend fun f(to: Dial) = connectTcp(to, TransportConfig.Default) { }" to "ClientTls",
            "suspend fun f(to: Dial, id: TlsIdentity) = connectTcp(to, TlsServerConfig.of(id)) { }" to "ClientTls",
            "suspend fun f(to: Dial) = connectTcp(to, ServerTls.Plaintext) { }" to "ClientTls",
            "suspend fun f(at: BindTo) = bindTcp(at, TlsConfig.Default) { }" to "ServerTls",
        )

    @Test
    fun eachIsRefusedForWhatIsWrongWithIt() {
        for ((code, said) in wrong) {
            assertContains(assertIs<CompileProbe.Result.Refused>(CompileProbe.compile("$prelude$code\n"), code).messages, said, false, code)
        }
    }

    /** The right spelling of each compiles, so the prelude and the names above are as an app has them. */
    @Test
    fun theRightOnesCompile() {
        val right =
            """
            fun key(k: KeyPin) = CertificateCheck.PinnedKey.of(KeyPins.of(k))
            fun hash(h: CertificateHash) = CertificateCheck.ShortLivedCertificate.of(h)
            fun own(r: TrustedRoots, v: ServerCertVerifier) = CertificateCheck.Required.Default.withRoots(r).withVerifiers(listOf(v))
            @OptIn(InsecureTlsApi::class) fun mine(v: ServerCertVerifier) = CertificateCheck.VerifiersOnly.of(v)
            fun tls(c: CertificateCheck) = TlsConfig.Default.withCertificateCheck(c)
            suspend fun open(to: Dial, c: CertificateCheck) = connectTcp(to, tls(c)) { }
            """.trimIndent()
        val r = CompileProbe.compile("$prelude$right\n")
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }
}
