package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.webtransport.WebTransportSubprotocol
import kotlin.test.Test
import kotlin.test.assertEquals

/** `WT-Available-Protocols` and `WT-Protocol` (draft-ietf-webtrans-http3-17 §3.3) as Structured Field Strings. */
class WebTransportSubprotocolTests {
    private fun list(value: String) = WebTransportSubprotocols.parseAvailable(value)

    private fun offered(vararg names: String) = AvailableProtocols.Offered(names.toList())

    private fun header(
        name: String,
        value: String,
    ) = QpackHeaderField(name, value)

    @Test
    fun list_parsesStringsInOrder_withWhitespaceAndParametersIgnored() {
        assertEquals(offered("a", "b"), list("\"a\", \"b\""))
        assertEquals(offered("a", "b"), list(" \"a\"\t,\"b\" "))
        assertEquals(offered("a", "b"), list("\"a\";x=1;y=\"z\", \"b\";flag"))
        assertEquals(offered("a\"b\\c"), list("\"a\\\"b\\\\c\""))
        assertEquals(offered(), list(""))
    }

    @Test
    fun list_anyMalformedOrNonStringMember_ignoresTheWholeField() {
        val bad =
            listOf(
                "token",
                "\"a\", token",
                "1",
                "(\"a\" \"b\")",
                "\"a\",",
                ",\"a\"",
                "\"a\" \"b\"",
                "\"unterminated",
                "\"bad\\n\"",
                "\"a\";",
                "\"a\";Key=1",
                "\"a\";x=",
                "\"café\"",
            )
        for (value in bad) assertEquals(AvailableProtocols.Ignored, list(value), value)
    }

    @Test
    fun item_isOneString() {
        assertEquals(ProtocolChoice.Answered("a"), WebTransportSubprotocols.parseChoice("\"a\""))
        assertEquals(ProtocolChoice.Answered("a"), WebTransportSubprotocols.parseChoice(" \"a\";p=1 "))
        for (value in listOf("", "a", "\"a\", \"b\"", "\"a\" x", "1")) {
            assertEquals(ProtocolChoice.Ignored, WebTransportSubprotocols.parseChoice(value), value)
        }
    }

    @Test
    fun encode_quotesAndEscapes_andRoundTrips() {
        val names = listOf("chat.v1", "a\"b\\c", "with space")
        val encoded = WebTransportSubprotocols.encodeAvailable(names) as SubprotocolEncoding.Encoded
        assertEquals(AvailableProtocols.Offered(names), list(encoded.value))
        assertEquals(SubprotocolEncoding.Encoded("\"x\""), WebTransportSubprotocols.encodeChosen("x"))
        assertEquals(SubprotocolEncoding.NothingToOffer, WebTransportSubprotocols.encodeAvailable(emptyList()))
        assertEquals(SubprotocolEncoding.Unencodable("café"), WebTransportSubprotocols.encodeAvailable(listOf("ok", "café")))
        assertEquals(SubprotocolEncoding.Unencodable("a\nb"), WebTransportSubprotocols.encodeChosen("a\nb"))
    }

    @Test
    fun resolve_agreesWhenAbsentIgnorableOrOffered() {
        val none = WebTransportSubprotocolResolution.Agreed(WebTransportSubprotocol.None)
        assertEquals(none, WebTransportSubprotocols.resolve(listOf("a"), emptyList()))
        assertEquals(none, WebTransportSubprotocols.resolve(listOf("a"), listOf(header("wt-protocol", "garbage"))))
        assertEquals(
            WebTransportSubprotocolResolution.Agreed(WebTransportSubprotocol.Chosen("b")),
            WebTransportSubprotocols.resolve(listOf("a", "b"), listOf(header("WT-Protocol", "\"b\""))),
        )
    }

    @Test
    fun resolve_mismatchWhenTheAnswerWasNotOffered_orNothingWasOffered() {
        assertEquals(
            WebTransportSubprotocolResolution.Mismatch("c"),
            WebTransportSubprotocols.resolve(listOf("a", "b"), listOf(header("wt-protocol", "\"c\""))),
        )
        assertEquals(
            WebTransportSubprotocolResolution.Mismatch("a"),
            WebTransportSubprotocols.resolve(emptyList(), listOf(header("wt-protocol", "\"a\""))),
        )
    }

    @Test
    fun offeredIn_joinsRepeatedFieldLines_andAbsentOffersNothing() {
        assertEquals(offered(), WebTransportSubprotocols.offeredIn(emptyList()))
        assertEquals(
            offered("a", "b"),
            WebTransportSubprotocols.offeredIn(
                listOf(header("wt-available-protocols", "\"a\""), header("Wt-Available-Protocols", "\"b\"")),
            ),
        )
        assertEquals(
            AvailableProtocols.Ignored,
            WebTransportSubprotocols.offeredIn(listOf(header("wt-available-protocols", "nope"))),
        )
    }
}
