package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The names JSSE does not take, and what a connect that has to check them does (the JDK's name check cannot hold them). */
class JsseServerNameTest {
    private val named = CertificateCheck.Required.Default
    private val chainOnly = CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)

    private fun nameOf(text: String) = JsseServerName.of(Host(text) as Host.Name)

    @Test
    fun onlyAHostNameOfRfc952IsGivenToJsse() {
        assertEquals("example.test", assertIs<JsseServerName.Taken>(nameOf("example.test.")).sni.asciiName)
        assertIs<JsseServerName.Taken>(nameOf("bücher.example"))
        for (text in listOf("a_b.test", "_sip.test", "-a.test", "a-.test")) assertEquals(JsseServerName.NotTaken, nameOf(text), text)
    }

    // The connect ends before it dials: the check runs ahead of the resolver and the socket.
    @Test
    fun aNameJsseDoesNotTakeEndsAConnectThatChecksTheName() {
        for (text in listOf("a_b.test", "_sip.test", "-a.test", "a-.test", "a_b.test.")) {
            val refused = assertFailsWith<TransportException>(text) { JsseServerName.requireTaken(Host(text), named) }
            assertEquals(Host(text).certificateHost, assertIs<TlsFault.ServerNameNotTaken>(refused.failure).name)
        }
    }

    @Test
    fun aConnectThatChecksNoNameGoesWithoutSni() {
        for (check in listOf(chainOnly, CertificateCheck.Skipped)) JsseServerName.requireTaken(Host("a_b.test"), check)
    }

    @Test
    fun aNameJsseTakesAndALiteralAreNeverRefused() {
        for (text in listOf(
            "example.test",
            "bücher.example",
            "a-b.test",
            "127.0.0.1",
            "[::1]",
        )) {
            JsseServerName.requireTaken(Host(text), named)
        }
    }

    @Test
    fun theRefusalNamesTheNameTheReasonAndWhatHelps() {
        val text = TlsFault.ServerNameNotTaken("a_b.test").description
        for (part in listOf(
            "a_b.test",
            "no server name",
            "another name",
            "HostnameCheck.Skipped",
        )) {
            assertTrue(part in text, "$part in $text")
        }
    }
}
