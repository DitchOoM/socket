package com.ditchoom.quic.quiche

import com.ditchoom.address.Host
import kotlin.test.Test
import kotlin.test.assertEquals

/** The server names a certificate's subject alternative names are for. */
class CertificateNamesTests {
    private fun dns(name: String) = listOf(2, name)

    private fun address(text: String) = listOf(7, text)

    private fun row(
        expected: Boolean,
        serverName: String,
        vararg names: List<Any>,
    ) = assertEquals(expected, certificateNames(names.toList(), serverName), "$serverName by ${names.toList()}")

    @Test
    fun aNameIsItselfWhateverTheCaseItWasCertifiedIn() {
        row(true, "a.example.test", dns("b.example.test"), dns("A.Example.TEST"))
        row(false, "a.example.test", dns("example.test"))
        row(false, "example.test", dns("a.example.test"))
        row(false, "a.example.test")
    }

    /** The name a connect is checked for is `Host.certificateHost`: lower case, no dot of the root, no brackets. */
    @Test
    fun aHostAsItWasTypedIsCheckedInItsCertificateForm() {
        row(true, Host("A.Example.Test.").certificateHost, dns("a.example.test"))
        row(true, Host("A.Example.Test.").certificateHost, dns("*.example.test"))
        row(true, Host("[2001:DB8::1]").certificateHost, address("2001:db8:0:0:0:0:0:1"))
        row(false, "a.example.test", dns("a.example.test."))
    }

    @Test
    fun aStarIsExactlyOneWholeLabel() {
        row(true, "a.example.test", dns("*.example.test"))
        row(false, "example.test", dns("*.example.test"))
        row(false, ".example.test", dns("*.example.test"))
        row(false, "b.a.example.test", dns("*.example.test"))
        row(false, "a.notexample.test", dns("*.example.test"))
        row(false, "ab.example.test", dns("a*.example.test"))
        row(false, "a.b.example.test", dns("*.*.example.test"))
        row(false, "a.b.example.test", dns("a.*.example.test"))
    }

    @Test
    fun aStarOverOneLabelOrNoneIsForNoName() {
        row(false, "a.test", dns("*.test"))
        row(false, "test", dns("*"))
        row(false, "a.test", dns("*."))
        row(false, "a.test", dns("*"))
    }

    /** U+212A, the Kelvin sign, is k in lower case. */
    @Test
    fun aNameOutsideAsciiIsForNoServer() {
        row(false, "bank.test", dns("ban\u212A.test"))
        row(false, "a.bank.test", dns("*.ban\u212A.test"))
        row(false, "a.test", dns("a.test\u0000"), dns("a.test\u0000.example"))
    }

    @Test
    fun anAddressIsMatchedWithAddressesOnly() {
        row(true, "192.0.2.1", address("192.0.2.1"))
        row(true, "2001:db8::1", address("2001:db8:0:0:0:0:0:1"))
        row(false, "192.0.2.1", address("192.0.2.2"))
        row(false, "192.0.2.1", dns("192.0.2.1"))
        row(false, "192.0.2.1", dns("*.0.2.1"))
        row(false, "a.test", address("a.test"))
    }

    @Test
    fun aNameOfAnotherKindIsForNoServer() {
        row(false, "a.test", listOf(1, "a.test"), listOf(6, "a.test"), listOf(2))
    }
}
