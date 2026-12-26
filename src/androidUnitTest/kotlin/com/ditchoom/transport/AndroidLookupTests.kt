@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.fail

/** What Android's lookup says is told as what it is: that a name does not exist it never says. */
class AndroidLookupTests {
    private val name = Host("example.test") as Host.Name
    private val home = AskedOn.DefaultNetwork(setOf(IpAddress("192.0.2.7")))

    /** Every text `gai_strerror` has for a lookup without an address. Android 9 to 17 answer the first for NXDOMAIN, SERVFAIL and silence. */
    private val words =
        listOf(
            "No address associated with hostname",
            "hostname nor servname provided, or not known",
            "Temporary failure in name resolution",
            "Non-recoverable failure in name resolution",
            "words of a later Android",
        )

    private fun failing(words: String): (String) -> Array<InetAddress> =
        { throw UnknownHostException("Unable to resolve host \"$it\": $words") }

    @Test
    fun aLookupWithoutAnAddressIsUnexplainedWhateverTheWords() {
        for (text in words) {
            for (network in listOf(home, AskedOn.Unseen)) {
                assertEquals(Resolution.Failed(name, ResolveFailure.Unexplained), androidLookup(name, failing(text)) { network }, text)
            }
        }
    }

    @Test
    fun aLookupWithoutAnAnswerIsATranslationNobodyKnows() =
        runBlocking {
            val config = TransportConfig.Default.withDialCheck(DialCheck.PublicAddressesOnly)
            val dial =
                DialCandidate(
                    SocketAddress(IpAddress("2a00:db8:122:344::a00:1"), Port(443)),
                    Dial("example.test", 443),
                    DialTransport.Stream,
                )
            for (text in words) {
                val network = Translations.ByDns { androidLookup(it, failing(text)) { home } }
                val refused = assertFailsWith<TransportException>(text) { config.asked(config.dialCheck, dial, network) }.failure
                assertEquals(
                    DialRefusal.TranslationUnknown(ResolveFailure.Unexplained),
                    assertIs<TransportFailure.Connect.NotAllowed>(refused).why,
                    text,
                )
            }
        }

    @Test
    fun aDeviceWithoutARouteHasNoNetworkWhateverTheWords() {
        for (text in words) {
            val answer = androidLookup(name, failing(text)) { AskedOn.DefaultNetwork(emptySet()) }
            assertEquals(Resolution.Failed(name, ResolveFailure.NoNetwork), answer, text)
        }
    }

    @Test
    fun anAppWithoutTheInternetPermissionGetsAnAnswerNotAnException() {
        val answer = androidLookup(name, { throw SecurityException("missing INTERNET permission?") }, { fail("asked for a route") })
        assertEquals(ResolveFailure.Os::class, (answer as Resolution.Failed).why::class)
    }

    @Test
    fun anAnswerIsNotFollowedByAQuestionAboutTheRoute() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val answer = androidLookup(name, { arrayOf(loopback) }, { fail("asked for a route") })
        assertEquals("127.0.0.1", (answer as Resolution.Resolved).candidates.single().toString())
    }
}
