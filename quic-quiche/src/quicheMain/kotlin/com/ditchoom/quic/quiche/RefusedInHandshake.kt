package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.readText
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedCertificate
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.TrustedRoots

/** Why BoringSSL refused the server in the handshake, or that it did not. */
internal sealed interface HandshakeRefusal {
    data object None : HandshakeRefusal

    class Of(
        val why: TrustFailure,
    ) : HandshakeRefusal
}

/** What a connection says of a server that its handshake refused: [check], made for a server called [serverName]. */
internal class RefusedInHandshake(
    private val check: CheckInHandshake,
    private val serverName: String,
) {
    /** Read out of quiche once its handshake failed, inside the connection, into memory of [factory]. */
    fun read(
        q: QuicheConnRef,
        factory: BufferFactory,
    ): HandshakeRefusal {
        if (check is CheckInHandshake.None) return HandshakeRefusal.None
        val record = factory.allocate(ROOM.bytes)
        try {
            val length =
                when (val at = NativeBytes.addressOf(record)) {
                    is ReadAddress.NotAddressable -> 0
                    is ReadAddress.At -> q.api.connPeerRefusal(q.handle, at.address, ROOM)
                }
            // Nothing was refused, or the record is longer than quiche ever writes one: the alert is then all there is to tell.
            if (length !in 1..ROOM) return HandshakeRefusal.None
            record.position(0)
            record.setLimit(length)
            // What is read out of it are views, and one of the record would keep its memory.
            return HandshakeRefusal.Of(failureIn(record.managedCopy()))
        } finally {
            record.freeNativeMemory()
        }
    }

    /** [record] as quiche's `PeerRefusal::to_bytes` writes it. */
    internal fun failureIn(record: ReadBuffer): TrustFailure =
        when (record.readByte().toInt()) {
            KEY -> {
                val keys = List(record.count()) { KeyPin.ofDigest(record.readBytes(SHA256_DIGEST_BYTES)) }
                TrustFailure.Key(keys, pinned())
            }
            else -> {
                val code = record.readInt()
                val verdict = ChainVerdict(faultOf(code), PlatformVerifyError.X509(code, record.text()))
                val sent = List(record.count()) { PresentedCertificate(subject = record.text(), issuer = record.text()) }
                TrustFailure.Chain(
                    PeerCertificateRejection.ChainNotVerified(serverName, verdict, rootsUsed(), PresentedChain.Certificates(sent)),
                )
            }
        }

    private fun pinned(): Set<KeyPin> =
        when (check) {
            CheckInHandshake.None -> emptySet()
            is CheckInHandshake.OwnKey -> check.pins.pins
            is CheckInHandshake.Chain ->
                when (val pins = check.pins) {
                    KeyPins.None -> emptySet()
                    is KeyPins.AnyOf -> pins.pins
                }
        }

    private fun rootsUsed(): TrustStoreUsed =
        when (check) {
            CheckInHandshake.None, is CheckInHandshake.OwnKey -> TrustStoreUsed.NotReported
            is CheckInHandshake.Chain ->
                when (check.roots) {
                    TrustedRoots.System -> TrustStoreUsed.SystemAnchors
                    is TrustedRoots.Only -> TrustStoreUsed.SuppliedAnchors
                    is TrustedRoots.SystemAnd -> TrustStoreUsed.SystemAndSupplied
                }
        }

    companion object {
        /** No server's handshake is judged here: this end is one, or nothing is checked in the handshake. */
        val Nobody = RefusedInHandshake(CheckInHandshake.None, "")

        private const val KEY = 2

        /** More than the record of 16 certificates with two names of 511 bytes each, or of the keys of the longest path. */
        private const val ROOM = 32 * 1024

        private fun ReadBuffer.count(): Int = readShort().toInt() and 0xFFFF

        private fun ReadBuffer.text(): String = readText(count())

        /** `X509_V_ERR_*` in the words every engine has. */
        private fun faultOf(code: Int): ChainFault =
            when (code) {
                2, 18, 19, 20, 21 -> ChainFault.UntrustedIssuer
                9 -> ChainFault.NotYetValid
                10 -> ChainFault.Expired
                62, 63, 64 -> ChainFault.NameMismatch
                else -> ChainFault.Other
            }
    }
}
