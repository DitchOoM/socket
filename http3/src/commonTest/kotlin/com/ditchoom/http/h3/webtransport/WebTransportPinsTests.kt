@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.webtransport.WebTransportOptions
import kotlin.test.Test
import kotlin.test.assertEquals

class WebTransportPinsTests {
    private fun hash(of: String) = CertificateHash.sha256(of.repeat(32).toReadBuffer()).getOrElse { error("$it") }

    private val quic = QuicClientOptions.Default

    private fun sessionPinning(vararg of: String) = WebTransportOptions.Default.withServerCertificateHashes(of.map(::hash))

    private fun checkOf(
        session: WebTransportOptions,
        check: QuicCertificateCheck,
    ): QuicCertificateCheck = session.on(quic.withCertificateCheck(check)).certificateCheck

    /** The session's hashes took the place of the connection's, and a server the connection had pinned was refused. */
    @Test
    fun theHashesOfTheConnectionAndOfTheSessionAreBothPinned() {
        val pinned = QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(hash("a"), hash("b")))
        assertEquals(
            QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(hash("a"), hash("b"), hash("c"))),
            checkOf(sessionPinning("b", "c"), pinned),
        )
        assertEquals(pinned, checkOf(WebTransportOptions.Default, pinned))
    }

    /** What a page in a browser gets: the hash alone, no authority. */
    @Test
    fun aSessionsHashesAloneDecideWhereTheConnectionNamesNoRootsOrPins() {
        val alone = QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(hash("a")))
        assertEquals(alone, checkOf(sessionPinning("a"), QuicCertificateCheck.Required.Default))
        assertEquals(alone, checkOf(sessionPinning("a"), QuicCertificateCheck.Skipped))
    }

    @Test
    fun theAppsOwnVerifiersAreKeptBesideASessionsHashes() {
        val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
        val kept = QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(hash("a"))).withVerifiers(listOf(verifier))
        assertEquals(kept, checkOf(sessionPinning("a"), QuicCertificateCheck.VerifiersOnly.of(verifier)))
        assertEquals(kept, checkOf(sessionPinning("a"), QuicCertificateCheck.Required.Default.withVerifiers(listOf(verifier))))
    }

    /** Roots the app chose, or pins it wanted beside the chain, are never dropped for a hash. */
    @Test
    fun aChainTheConnectionAsksForIsCheckedBesideASessionsHashes() {
        val pem = "-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----\n"
        val own = QuicCertificateCheck.Required.Default.withRoots(ClientTrust.Anchors(pem.toReadBuffer()))
        assertEquals(own.withPins(LeafPins.AnyOf.of(hash("a"))), checkOf(sessionPinning("a"), own))
        val both = QuicCertificateCheck.Required.Default.withPins(LeafPins.AnyOf.of(hash("b")))
        assertEquals(
            QuicCertificateCheck.Required.Default.withPins(LeafPins.AnyOf.of(hash("b"), hash("a"))),
            checkOf(sessionPinning("a"), both),
        )
    }
}
