package com.ditchoom.quic

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.SessionTrust
import com.ditchoom.quic.session.TicketOffer
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientTrust
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** A ticket's serialized form carries the check it was won under, and the key of a store goes by the same one. */
class SessionTicketFormTests {
    private val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
    private val host = Host("example.test")

    /** One of each kind, and each part a check has changed once. */
    private val checks: List<QuicCertificateCheck> =
        QuicCertificateCheck.Required.Default.let { required ->
            listOf(
                required,
                required.withRoots(anchors("one")),
                required.withRoots(anchors("two")),
                required.withPins(pins(1)),
                required.withPins(pins(2)),
                required.withPins(pins(1, 2)),
                required.withVerifiers(listOf(verifier)),
                QuicCertificateCheck.PinnedOnly.of(pins(1)),
                QuicCertificateCheck.PinnedOnly.of(pins(2)),
                QuicCertificateCheck.PinnedOnly.of(pins(1)).withVerifiers(listOf(verifier)),
                QuicCertificateCheck.VerifiersOnly.of(verifier),
                QuicCertificateCheck.VerifiersOnly.of(ServerCertVerifier { ServerCertVerdict.Rejected("no") }),
                QuicCertificateCheck.Skipped,
            )
        }

    @Test
    fun aTicketIsOfferedUnderItsOwnCheckAndNoOther() {
        for (won in checks) {
            val ticket = issued(won)
            for (now in checks) {
                val offer = ticket.offerUnder(SessionTrust.of(host, now))
                if (won ===
                    now
                ) {
                    assertEquals(SESSION, textOf(offer))
                } else {
                    assertEquals(ANOTHER, why(offer), "won under $won, offered under $now")
                }
            }
            assertEquals(ANOTHER, why(ticket.offerUnder(SessionTrust.of(Host("other.test"), won))), "another name")
        }
    }

    @Test
    fun aStoreKeepsTicketsApartByTheSameCheck() {
        val keys = checks.map { QuicSessionKey.of(host, Port(443), QuicClientOptions.Default.withCertificateCheck(it)) }
        for (i in keys.indices) for (j in keys.indices) if (i == j) assertEquals(keys[i], keys[j]) else assertNotEquals(keys[i], keys[j])
        assertEquals(SessionTrust.of(host, checks.first()), keys.first().trust)
    }

    /** A stored ticket is the same one, but for verifiers: code cannot be written, so nobody can say that it was the same. */
    @Test
    fun aRestoredTicketIsOfferedAsBeforeUnlessVerifiersDecided() {
        for (won in checks) {
            val restored = issued(won).let { QuicSessionTicket.restore(it.serialized(), it.protocol) }
            val offer = restored.offerUnder(SessionTrust.of(host, won))
            if (SessionTrust.of(host, won) in withVerifiers()) {
                assertEquals(ANOTHER, why(offer), "$won")
            } else {
                assertEquals(SESSION, textOf(offer), "$won")
                assertEquals(issued(won), restored)
            }
        }
    }

    /** What an earlier version stored, what was cut short anywhere, and what was never a ticket: each is a ticket that is not offered. */
    @Test
    fun aFormThatDoesNotSayItsCheckIsNotOffered() {
        val trust = SessionTrust.of(host, QuicCertificateCheck.Skipped)
        val whole = issued(QuicCertificateCheck.Skipped).serialized()
        val head = whole.remaining() - SESSION.length
        for (length in 0 until head) {
            whole.position(0)
            whole.setLimit(length)
            assertEquals(UNREADABLE, why(QuicSessionTicket.restore(whole, PROTOCOL).offerUnder(trust)), "cut at $length")
        }
        val earlier = BufferFactory.managed().allocate(64.bytes)
        earlier.writeLong(40)
        repeat(56) { earlier.writeByte(it.toByte()) }
        earlier.resetForRead()
        assertEquals(UNREADABLE, why(QuicSessionTicket.restore(earlier, PROTOCOL).offerUnder(trust)))
        assertEquals(UNREADABLE, why(QuicSessionTicket.restore("not a ticket".repeat(8).toReadBuffer(), PROTOCOL).offerUnder(trust)))
    }

    /** The bytes stored tickets have, on every platform: a change here makes every stored ticket worth nothing. */
    @Test
    fun theFormIsTheSameEverywhere() {
        val pinned =
            QuicCertificateCheck.Required.Default
                .withRoots(anchors("one"))
                .withPins(pins(1))
        assertEquals(DEFAULT_FORM, hex(issued(QuicCertificateCheck.Required.Default).serialized()))
        assertEquals(PINNED_FORM, hex(issued(pinned).serialized()))
    }

    private fun withVerifiers() =
        checks
            .filter {
                "erifiers=[]" !in "$it" && it != QuicCertificateCheck.Skipped
            }.map { SessionTrust.of(host, it) }

    private fun issued(check: QuicCertificateCheck) =
        QuicSessionTicket.issued(SESSION.toReadBuffer(), PROTOCOL, SessionTrust.of(host, check))

    private fun anchors(name: String) =
        ClientTrust.Anchors("-----BEGIN CERTIFICATE-----\n$name\n-----END CERTIFICATE-----\n".toReadBuffer())

    private fun pins(vararg of: Int): LeafPins.AnyOf {
        val hashes =
            of.map { n ->
                CertificateHash(
                    BufferFactory
                        .managed()
                        .allocate(32.bytes)
                        .also { b ->
                            repeat(32) { b.writeByte(n.toByte()) }
                        }.also { it.resetForRead() },
                )
            }
        return assertIs<LeafPins.AnyOf.Made.Ok>(LeafPins.AnyOf.of(hashes)).pins
    }

    private fun textOf(offer: TicketOffer): String {
        val session = assertIs<TicketOffer.Session>(offer).serialized
        return session.readText(session.remaining())
    }

    private fun why(offer: TicketOffer): QuicFullHandshakeReason = assertIs<TicketOffer.Withheld>(offer).why

    private fun hex(bytes: ReadBuffer): String =
        buildString { while (bytes.hasRemaining()) append((bytes.readByte().toInt() and 0xff).toString(16).padStart(2, '0')) }

    private companion object {
        const val SESSION = "the engine's session"
        val PROTOCOL = ApplicationProtocol("test")
        val ANOTHER: QuicFullHandshakeReason = QuicFullHandshakeReason.TicketNotOffered.WonUnderAnotherCheck
        val UNREADABLE: QuicFullHandshakeReason = QuicFullHandshakeReason.TicketNotOffered.Unreadable
        const val DEFAULT_FORM =
            "5153540100a19f0d542578c6e9dd359089f0faae4a2523e8cc23392ebe9434fd41ad410e30" +
                "74686520656e67696e6527732073657373696f6e"
        const val PINNED_FORM =
            "51535401009842d86c60d48cd59cea62cfc24dda790c07d75d93c18ab428805370baeaf056" +
                "74686520656e67696e6527732073657373696f6e"
    }
}
