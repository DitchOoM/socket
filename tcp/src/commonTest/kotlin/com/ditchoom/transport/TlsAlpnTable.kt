@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.agreedOn
import com.ditchoom.tcp.noneAgreed
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.InvalidApplicationProtocolException
import com.ditchoom.transport.tls.ProtocolNegotiation

/** What an ALPN input comes to: the offer it makes, or the answer to it. */
internal sealed interface AlpnVerdict {
    /** The offer is made: its names in order, as the octets each occupies on the wire. */
    data class EnginePart(
        val octets: List<Int>,
    ) : AlpnVerdict

    /** The offer cannot be made: no [ApplicationProtocol] or offer of this shape exists. */
    data class Refused(
        val why: String,
    ) : AlpnVerdict

    /** The handshake answers with this negotiation. */
    data class Answered(
        val negotiation: ProtocolNegotiation,
    ) : AlpnVerdict

    /** The handshake fails with a [SSLProtocolException]: the server picked a protocol that was not offered. */
    data object FailsAsProtocolError : AlpnVerdict
}

/** One input of the table: build an offer of [names], or answer [offered] when the server picks [picked] (`null`: none). */
internal sealed interface AlpnInput {
    class Offer(
        val names: List<String>,
    ) : AlpnInput

    class Answer(
        val offered: List<String>,
        val picked: String?,
    ) : AlpnInput
}

/**
 * ALPN (RFC 7301) as the stack owns it: what an offer may hold (section 3.1: a name is 1 to 255 octets, the whole list
 * fits its 16-bit length) and what a client does with the server's choice (section 3.1: it picks one of the offered, byte
 * for byte; section 3.2: no_application_protocol is the server's, typed by each platform and run live by `TlsAlpnTests`).
 */
internal class TlsAlpnTable : ConformanceTable<AlpnVerdict>("tls-alpn") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 0)

    class Row(
        val id: CaseId.Rfc,
        val input: AlpnInput,
        val verdict: AlpnVerdict,
    )

    private fun offer(
        section: String,
        rule: String,
        names: List<String>,
        verdict: AlpnVerdict,
    ) = Row(CaseId.Rfc(7301, section, rule), AlpnInput.Offer(names), verdict)

    private fun answer(
        section: String,
        rule: String,
        offered: List<String>,
        picked: String?,
        verdict: AlpnVerdict,
    ) = Row(CaseId.Rfc(7301, section, rule), AlpnInput.Answer(offered, picked), verdict)

    private fun agreed(name: String) = AlpnVerdict.Answered(ProtocolNegotiation.Agreed(ApplicationProtocol(name)))

    val rows: List<Row> =
        listOf(
            offer("3.1", "h2 then http/1.1 are offered in order", listOf("h2", "http/1.1"), AlpnVerdict.EnginePart(listOf(2, 8))),
            offer("3.1", "a one-octet name is offered", listOf("x"), AlpnVerdict.EnginePart(listOf(1))),
            offer("3.1", "a 255-octet name is offered", listOf("a".repeat(255)), AlpnVerdict.EnginePart(listOf(255))),
            offer("3.1", "a 256-octet name is refused", listOf("a".repeat(256)), AlpnVerdict.Refused("TooLong(octets=256)")),
            offer("3.1", "an empty name is refused", listOf(""), AlpnVerdict.Refused("Empty")),
            offer(
                "3.1",
                "a name counts its UTF-8 octets, not its characters",
                listOf("é".repeat(128)),
                AlpnVerdict.Refused("TooLong(octets=256)"),
            ),
            offer("3.1", "a two-octet character is two octets", listOf("é"), AlpnVerdict.EnginePart(listOf(2))),
            offer("3.1", "an astral character is four octets", listOf("😀"), AlpnVerdict.EnginePart(listOf(4))),
            offer(
                "3.1",
                "an unpaired high surrogate is refused",
                listOf(unpaired('a', Char(0xD83D))),
                AlpnVerdict.Refused("UnpairedSurrogate(index=1)"),
            ),
            offer(
                "3.1",
                "an unpaired low surrogate is refused",
                listOf(unpaired(Char(0xDE00))),
                AlpnVerdict.Refused("UnpairedSurrogate(index=0)"),
            ),
            offer("3.1", "no names is an empty offer", emptyList(), AlpnVerdict.EnginePart(emptyList())),
            offer(
                "3.1",
                "an offer of 255-octet names is cut at its 16-bit length",
                List(257) {
                    "a".repeat(255)
                },
                AlpnVerdict.Refused("OfferTooLong(octets=65792)"),
            ),
            offer(
                "3.1",
                "an offer exactly at its 16-bit length is made",
                List(255) { "a".repeat(255) } + listOf("a".repeat(254)),
                AlpnVerdict.EnginePart(
                    List(255) { 255 } + listOf(254),
                ),
            ),
            answer("3.1", "the protocol the server picked is the agreed one", listOf("h2", "http/1.1"), "http/1.1", agreed("http/1.1")),
            answer("3.1", "the first offered is agreed when the server picks it", listOf("h2", "http/1.1"), "h2", agreed("h2")),
            answer(
                "3.1",
                "a server that picks none leaves the offer not negotiated",
                listOf("h2"),
                null,
                AlpnVerdict.Answered(ProtocolNegotiation.NotNegotiated),
            ),
            answer("3.1", "no offer and no pick is not offered", emptyList(), null, AlpnVerdict.Answered(ProtocolNegotiation.NotOffered)),
            answer("3.1", "a pick that was not offered fails the handshake", listOf("h2"), "http/1.1", AlpnVerdict.FailsAsProtocolError),
            answer("3.1", "a pick differing only in case was not offered", listOf("h2"), "H2", AlpnVerdict.FailsAsProtocolError),
            answer("3.1", "a pick when nothing was offered fails the handshake", emptyList(), "h2", AlpnVerdict.FailsAsProtocolError),
        )

    override val cases: List<Case<AlpnVerdict>> = rows.map { Case(it.id, Script(emptyList()), it.verdict) }

    override fun observe(
        case: Case<AlpnVerdict>,
        steps: List<Step>,
    ): AlpnVerdict =
        when (val input = rows.first { it.id == case.id }.input) {
            is AlpnInput.Offer ->
                try {
                    val names = input.names.map { ApplicationProtocol(it) }
                    AlpnVerdict.EnginePart(ApplicationProtocol.checkedOffer(names).map { it.octets })
                } catch (e: InvalidApplicationProtocolException) {
                    AlpnVerdict.Refused(e.reason.toString())
                }
            is AlpnInput.Answer -> {
                val config = TlsConfig.Default.withApplicationProtocols(input.offered.map { ApplicationProtocol(it) })
                val picked = input.picked
                try {
                    AlpnVerdict.Answered(if (picked == null) config.noneAgreed() else config.agreedOn(picked))
                } catch (thrown: TransportException) {
                    if (thrown.failure !is TlsFault) throw thrown
                    AlpnVerdict.FailsAsProtocolError
                }
            }
        }
}

/** Joined at run time: folded into a constant, Kotlin/JS can write an unpaired surrogate out as "?". */
private fun unpaired(vararg chars: Char): String = chars.concatToString()
