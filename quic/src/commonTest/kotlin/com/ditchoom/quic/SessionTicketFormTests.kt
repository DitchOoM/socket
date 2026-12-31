package com.ditchoom.quic

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.SessionTrust
import com.ditchoom.quic.session.TicketOffer
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.fail

/** A ticket's serialized form carries the check it was won under, and the key of a store goes by the same one. */
class SessionTicketFormTests {
    private val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
    private val host = Host("example.test")

    /** One of each kind, and each part a check has changed once: each pair asks for something else. */
    private val checks: List<CertificateCheck> =
        CertificateCheck.Required.Default.let { required ->
            listOf(
                required,
                required.withRoots(TwoAuthorities.one),
                required.withRoots(TwoAuthorities.two),
                required.withRoots(TwoAuthorities.besideOne),
                required.withHostnameCheck(HostnameCheck.Skipped),
                required.withPins(KeyPins.of(pin(1))),
                required.withPins(KeyPins.of(pin(2))),
                required.withPins(KeyPins.of(pin(1), pin(2))),
                required.withVerifiers(listOf(verifier)),
                CertificateCheck.PinnedKey.of(KeyPins.of(pin(1))),
                CertificateCheck.PinnedKey.of(KeyPins.of(pin(2))),
                CertificateCheck.PinnedKey.of(KeyPins.of(pin(1))).withVerifiers(listOf(verifier)),
                CertificateCheck.ShortLivedCertificate.of(hash(1)),
                CertificateCheck.ShortLivedCertificate.of(hash(2)),
                CertificateCheck.ShortLivedCertificate.of(hash(1)).withVerifiers(listOf(verifier)),
                CertificateCheck.VerifiersOnly.of(verifier),
                CertificateCheck.VerifiersOnly.of(ServerCertVerifier { ServerCertVerdict.Rejected("no") }),
                CertificateCheck.Skipped,
            )
        }

    /** Beside each check, a WebTransport session's hashes ask for more. */
    @Test
    fun theHashesOfASessionArePartOfWhatATicketWasWonUnder() {
        for (check in checks) {
            val options = QuicClientOptions.Default.withCertificateCheck(check)
            val named = listOf(emptyList(), listOf(hash(1)), listOf(hash(2)), listOf(hash(1), hash(2)))
            val keys = named.map { QuicSessionKey.of(host, Port(443), options.withSessionHashes(it)) }
            assertEquals(named.size, keys.toSet().size, "$check")
        }
    }

    /** Pins are a set: the same two ask the same in either order. */
    @Test
    fun equalChecksHaveOneTrust() {
        val pinned = CertificateCheck.PinnedKey.of(KeyPins.of(pin(1), pin(2)))
        val turned = CertificateCheck.PinnedKey.of(KeyPins.of(pin(2), pin(1)))
        assertEquals<CertificateCheck>(pinned, turned)
        assertEquals(trust(pinned), trust(turned))
    }

    @Test
    fun aTicketIsOfferedUnderItsOwnCheckAndNoOther() {
        for (won in checks) {
            val ticket = issued(won)
            for (now in checks) {
                val offer = ticket.offerUnder(trust(now))
                if (won ===
                    now
                ) {
                    assertEquals(SESSION, textOf(offer))
                } else {
                    assertEquals(ANOTHER, why(offer), "won under $won, offered under $now")
                }
            }
            assertEquals(ANOTHER, why(ticket.offerUnder(SessionTrust.of(Host("other.test"), won, emptyList()))), "another name")
        }
    }

    @Test
    fun aStoreKeepsTicketsApartByTheSameCheck() {
        val keys = checks.map { QuicSessionKey.of(host, Port(443), QuicClientOptions.Default.withCertificateCheck(it)) }
        for (i in keys.indices) for (j in keys.indices) if (i == j) assertEquals(keys[i], keys[j]) else assertNotEquals(keys[i], keys[j])
        assertEquals(trust(checks.first()), keys.first().trust)
    }

    /** A stored ticket is the same one, but for verifiers: code cannot be written, so nobody can say that it was the same. */
    @Test
    fun aRestoredTicketIsOfferedAsBeforeUnlessVerifiersDecided() {
        for (won in checks) {
            val restored = issued(won).let { QuicSessionTicket.restore(it.serialized(), it.protocol) }
            val offer = restored.offerUnder(trust(won))
            if (trust(won) in withVerifiers()) {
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
        val trust = trust(CertificateCheck.Skipped)
        val whole = issued(CertificateCheck.Skipped).serialized()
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
            CertificateCheck.Required.Default
                .withRoots(TwoAuthorities.one)
                .withPins(KeyPins.of(pin(1)))
        assertEquals(DEFAULT_FORM, hex(issued(CertificateCheck.Required.Default).serialized()))
        assertEquals(PINNED_FORM, hex(issued(pinned).serialized()))
    }

    private fun withVerifiers() =
        checks
            .filter {
                "erifiers=[]" !in "$it" && it != CertificateCheck.Skipped
            }.map { trust(it) }

    private fun issued(check: CertificateCheck) = QuicSessionTicket.issued(SESSION.toReadBuffer(), PROTOCOL, trust(check))

    private fun trust(check: CertificateCheck) = SessionTrust.of(host, check, emptyList())

    private fun digest(n: Int) =
        BufferFactory.managed().allocate(32.bytes).also { b ->
            repeat(32) { b.writeByte(n.toByte()) }
            b.resetForRead()
        }

    private fun pin(n: Int) = KeyPin.ofDigest(digest(n))

    private fun hash(n: Int) = CertificateHash.sha256(digest(n)).getOrElse { fail("$it") }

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
            "5153540100107f535f8e6c6d720b6ce5c36b61dcf53ab93a61c5ef7246b91003559edca5e0" +
                "74686520656e67696e6527732073657373696f6e"
        const val PINNED_FORM =
            "5153540100079687bf091c52fb718ae725709ef46dfa5b10dcc2553506e4318be638eea051" +
                "74686520656e67696e6527732073657373696f6e"
    }
}
