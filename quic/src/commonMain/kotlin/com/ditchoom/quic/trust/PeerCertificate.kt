@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.trust

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.secure
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.outcome.Value
import com.ditchoom.quic.Der
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.KeyMaterialPart
import com.ditchoom.quic.P256KeyPair
import com.ditchoom.quic.P256_MAX_SIGNATURE_BYTES
import com.ditchoom.quic.PeerCertificateBackend
import com.ditchoom.quic.buildOffTheCallersThread
import com.ditchoom.quic.pem
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.MAX_PINNED_CERTIFICATE_VALIDITY
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A certificate validity period a browser accepts for `serverCertificateHashes`: whole seconds, positive,
 * and at most [MAX_PINNED_CERTIFICATE_VALIDITY] (14 days). A longer one cannot be constructed.
 */
class PeerCertificateValidity private constructor(
    val duration: Duration,
) {
    /** The outcome of [of]. */
    sealed interface Result {
        @Value
        class Valid(
            val validity: PeerCertificateValidity,
        ) : Result

        /** [requested] is longer than [MAX_PINNED_CERTIFICATE_VALIDITY]. */
        @Value
        class ExceedsMaximum(
            val requested: Duration,
        ) : Result

        /** [requested] is shorter than one second. */
        @Value
        class NotPositive(
            val requested: Duration,
        ) : Result
    }

    override fun equals(other: Any?): Boolean = other is PeerCertificateValidity && other.duration == duration

    override fun hashCode(): Int = duration.hashCode()

    override fun toString(): String = "PeerCertificateValidity($duration)"

    companion object {
        /** The longest validity the W3C constraints allow: 14 days. */
        val Maximum: PeerCertificateValidity = PeerCertificateValidity(MAX_PINNED_CERTIFICATE_VALIDITY)

        /** [duration], truncated to whole seconds (X.509 time precision), as a validity. */
        fun of(duration: Duration): Result {
            val whole = duration.inWholeSeconds.seconds
            return when {
                duration > MAX_PINNED_CERTIFICATE_VALIDITY -> Result.ExceedsMaximum(duration)
                whole <= Duration.ZERO -> Result.NotPositive(duration)
                else -> Result.Valid(PeerCertificateValidity(whole))
            }
        }
    }
}

/**
 * How far [PeerCertificateSupport.Available.mint] backdates `notBefore` by default, so a peer whose clock
 * runs ahead of the browser's still presents a currently valid certificate.
 */
val PEER_CERTIFICATE_CLOCK_SKEW_ALLOWANCE: Duration = 1.hours

/** Whether this QUIC stack can mint a [PeerCertificate]; read it from [com.ditchoom.quic.QuicEngine.peerCertificates]. */
sealed interface PeerCertificateSupport {
    /** The engine supplies the crypto; [mint] mints certificates. */
    @Value
    class Available
        @InternalQuicApi
        constructor(
            private val backend: PeerCertificateBackend,
            /** The clocks a certificate's start is read on when [mint] is given none. */
            private val clocks: Clocks,
        ) : PeerCertificateSupport {
            /**
             * Mint a fresh self-signed ECDSA P-256 X.509 v3 certificate valid from [notBefore] (truncated to
             * whole seconds) for [validity]. Throws [PeerCertificateException].
             *
             * Safe to call from any thread, including the Android main thread or a desktop UI thread: key
             * generation reads the OS entropy source, and that work runs on an IO dispatcher, never on the
             * caller's thread. A certificate that finishes just as the caller is cancelled is closed (its key
             * wiped), not leaked.
             */
            @OptIn(InternalIoApi::class)
            suspend fun mint(
                validity: PeerCertificateValidity = PeerCertificateValidity.Maximum,
                notBefore: Instant = clocks.wall.now() - PEER_CERTIFICATE_CLOCK_SKEW_ALLOWANCE,
            ): PeerCertificate {
                val start = Instant.fromEpochSeconds(notBefore.epochSeconds)
                return buildOffTheCallersThread(onAbandoned = { it.close() }) { generatePeerCertificate(backend, validity, start) }
            }
        }

    /** No certificate can be minted here (the engine has no crypto for it, or no server at all). */
    data object Unavailable : PeerCertificateSupport
}

/**
 * A self-signed certificate meeting the W3C WebTransport `serverCertificateHashes` constraints — X.509 v3,
 * ECDSA P-256, validity at most 14 days — together with its private key, for a QUIC server that browsers
 * reach by hash instead of by CA. Minted by [PeerCertificateSupport.Available.mint]; served by
 * [com.ditchoom.quic.QuicListener.Companion.bind] through [withIdentity] (and the `bindHttp3` overloads that take one).
 *
 * Hand [hash] to the browser (`serverCertificateHashes: [{ algorithm: "sha-256", value }]`) through your
 * signalling channel. The certificate never renews itself: mint a successor before [renewAt] and publish
 * its hash alongside this one while both are valid.
 *
 * The private key lives in native memory from generation until [close], which wipes it. A bind reads it there; it is
 * never written to a file. [hash], [der],
 * [notBefore] and [notAfter] stay readable after [close].
 */
class PeerCertificate internal constructor(
    private val certificateDer: ReadBuffer,
    private val certificatePem: PlatformBuffer,
    private val privateKeyPem: PlatformBuffer,
    /** Start of the validity window (inclusive). */
    val notBefore: Instant,
    val validity: PeerCertificateValidity,
    /** SHA-256 over the certificate's DER: the `serverCertificateHashes` value. */
    val hash: CertificateHash,
) : AutoCloseable {
    /** End of the validity window: [notBefore] + [validity]. */
    val notAfter: Instant = notBefore + validity.duration

    private val key = AtomicReference<KeyState>(KeyState.Open(0))

    /** The certificate's DER encoding, as a fresh read-only view each call. */
    fun der(): ReadBuffer = certificateDer.slice()

    /** When to have a successor published: [lead] before [notAfter]. */
    fun renewAt(lead: Duration): Instant = notAfter - lead

    /**
     * Runs [block], which binds a server or connects a client, with the certificate and its key as a [TlsIdentity]: views of this certificate's own memory, so
     * use the identity in [block] only. Nothing is written to a file. Throws [PeerCertificateException] with
     * [PeerCertificateFailure.Closed] after [close].
     *
     * ```kotlin given="certificate: PeerCertificate, at: BindTo, alpn: Alpn"
     * certificate.withIdentity { identity -> bindQuic(Quiche, at, alpn, QuicTlsConfig.of(identity)) { serve { println(awaitEnd()) } } }
     * ```
     */
    suspend fun <R> withIdentity(block: suspend (TlsIdentity) -> R): R {
        borrow()
        try {
            return block(TlsIdentity.pem(certificatePem, privateKeyPem))
        } finally {
            release()
        }
    }

    /** Wipe and free the private key. Idempotent. Takes effect once no bind or connect is using the key. */
    override fun close() {
        while (true) {
            when (val state = key.load()) {
                is KeyState.Open ->
                    if (state.borrows == 0) {
                        if (key.compareAndSet(state, KeyState.Released)) return wipe()
                    } else if (key.compareAndSet(state, KeyState.Closing(state.borrows))) {
                        return
                    }
                is KeyState.Closing, KeyState.Released -> return
            }
        }
    }

    override fun toString(): String = "PeerCertificate($hash, $notBefore..$notAfter)"

    private fun borrow() {
        while (true) {
            when (val state = key.load()) {
                is KeyState.Open -> if (key.compareAndSet(state, KeyState.Open(state.borrows + 1))) return
                is KeyState.Closing, KeyState.Released -> throw PeerCertificateException(PeerCertificateFailure.Closed)
            }
        }
    }

    private fun release() {
        while (true) {
            when (val state = key.load()) {
                is KeyState.Open -> if (key.compareAndSet(state, KeyState.Open(state.borrows - 1))) return
                is KeyState.Closing ->
                    if (state.borrows == 1) {
                        if (key.compareAndSet(state, KeyState.Released)) return wipe()
                    } else if (key.compareAndSet(state, KeyState.Closing(state.borrows - 1))) {
                        return
                    }
                // Unreachable: every release follows its own borrow, which excludes Released.
                KeyState.Released -> return
            }
        }
    }

    private fun wipe() {
        privateKeyPem.freeNativeMemory()
        certificatePem.freeNativeMemory()
    }

    /** Who may still read the private key. */
    private sealed interface KeyState {
        class Open(
            val borrows: Int,
        ) : KeyState

        /** [close] was called while [borrows] binds were reading the key; the last one wipes it. */
        class Closing(
            val borrows: Int,
        ) : KeyState

        data object Released : KeyState
    }
}

private const val OID_ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"
private const val OID_EC_PUBLIC_KEY = "1.2.840.10045.2.1"
private const val OID_PRIME256V1 = "1.2.840.10045.3.1.7"
private const val OID_COMMON_NAME = "2.5.4.3"
private const val OID_EXTENDED_KEY_USAGE = "2.5.29.37"
private const val OID_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"

private const val X509_VERSION_3 = 2
private const val PKCS8_VERSION = 0
private const val EC_PRIVATE_KEY_VERSION = 1
private const val EC_PRIVATE_KEY_PUBLIC_KEY_TAG = 1
private const val TBS_EXTENSIONS_TAG = 3
private const val COMMON_NAME = "webtransport-peer"

private const val P256_PUBLIC_KEY_BYTES = 65
private const val P256_PRIVATE_KEY_BYTES = 32
private const val SHA256_BYTES = 32
private const val SERIAL_BYTES = 16
private const val UNCOMPRESSED_POINT = 0x04
private const val DER_SEQUENCE = 0x30
private const val SERIAL_TOP_BITS_CLEAR = 0x3F
private const val SERIAL_POSITIVE_BIT = 0x40

/** Upper bound for any secret buffer here: the PKCS#8 DER and its PEM armor are each well under this. */
private const val PRIVATE_KEY_PEM_MAX_BYTES = 1024

/**
 * Mint the certificate. Key material and every intermediate that holds it are native buffers freed (and,
 * for secrets, zeroed) before this returns; the public [PeerCertificate.der] and [PeerCertificate.hash] are
 * GC-managed copies, so they outlive [PeerCertificate.close].
 */
private fun generatePeerCertificate(
    backend: PeerCertificateBackend,
    validity: PeerCertificateValidity,
    notBefore: Instant,
): PeerCertificate {
    val native = BufferFactory.deterministic()
    val notBeforeDer = Der.time(notBefore)
    val notAfterDer = Der.time(notBefore + validity.duration)
    backend.generateKeyPair().use { keyPair ->
        val publicKey = native.allocate(P256_PUBLIC_KEY_BYTES.bytes)
        val serial = native.allocate(SHA256_BYTES.bytes)
        try {
            keyPair.writePublicKey(publicKey)
            publicKey.resetForRead()
            if (publicKey.remaining() != P256_PUBLIC_KEY_BYTES || publicKey[0].toInt() != UNCOMPRESSED_POINT) {
                malformed(KeyMaterialPart.PublicKey, publicKey)
            }
            // A positive 16-byte serial that is unique per key: the leading bytes of the key's SHA-256.
            backend.sha256(publicKey, serial)
            serial.set(0, ((serial[0].toInt() and SERIAL_TOP_BITS_CLEAR) or SERIAL_POSITIVE_BIT).toByte())
            serial.position(0)
            serial.setLimit(SERIAL_BYTES)

            val algorithm = Der.sequence(Der.oid(OID_ECDSA_WITH_SHA256))
            val name = Der.sequence(Der.set(Der.sequence(Der.oid(OID_COMMON_NAME), Der.utf8String(COMMON_NAME))))
            val p256 = Der.sequence(Der.oid(OID_EC_PUBLIC_KEY), Der.oid(OID_PRIME256V1))
            val tbs =
                Der
                    .sequence(
                        Der.explicit(0, Der.smallInteger(X509_VERSION_3)),
                        Der.unsignedInteger(serial),
                        algorithm,
                        name,
                        Der.sequence(notBeforeDer, notAfterDer),
                        name,
                        Der.sequence(p256, Der.bitString(publicKey)),
                        Der.explicit(
                            TBS_EXTENSIONS_TAG,
                            Der.sequence(
                                Der.sequence(
                                    Der.oid(OID_EXTENDED_KEY_USAGE),
                                    Der.octetString(Der.sequence(Der.oid(OID_SERVER_AUTH))),
                                ),
                            ),
                        ),
                    ).encode(native)
            val signature = native.allocate(P256_MAX_SIGNATURE_BYTES.bytes)
            val certificate =
                try {
                    keyPair.sign(tbs, signature)
                    signature.resetForRead()
                    if (signature.remaining() == 0 || signature[0].toInt() != DER_SEQUENCE) {
                        malformed(KeyMaterialPart.Signature, signature)
                    }
                    Der.sequence(Der.encoded(tbs), algorithm, Der.bitString(signature)).encode(native)
                } finally {
                    tbs.freeNativeMemory()
                    signature.freeNativeMemory()
                }
            try {
                val hash = native.allocate(SHA256_BYTES.bytes)
                try {
                    backend.sha256(certificate, hash)
                    hash.resetForRead()
                    val certificatePem = pem("CERTIFICATE", certificate, native)
                    val privateKeyPem =
                        try {
                            privateKeyPem(keyPair, publicKey, p256, native)
                        } catch (t: Throwable) {
                            certificatePem.freeNativeMemory()
                            throw t
                        }
                    return PeerCertificate(
                        certificateDer = certificate.managedCopy(),
                        certificatePem = certificatePem,
                        privateKeyPem = privateKeyPem,
                        notBefore = notBefore,
                        validity = validity,
                        hash = CertificateHash(hash.managedCopy()),
                    )
                } finally {
                    hash.freeNativeMemory()
                }
            } finally {
                certificate.freeNativeMemory()
            }
        } finally {
            publicKey.freeNativeMemory()
            serial.freeNativeMemory()
        }
    }
}

private fun malformed(
    part: KeyMaterialPart,
    written: ReadBuffer,
): Nothing = throw PeerCertificateException(PeerCertificateFailure.MalformedKeyMaterial(part, written.remaining().bytes))

/** RFC 5208 PKCS#8 `PrivateKeyInfo` wrapping an RFC 5915 `ECPrivateKey`, as PEM; every intermediate is zeroed. */
private fun privateKeyPem(
    keyPair: P256KeyPair,
    publicKey: ReadBuffer,
    p256: Der,
    native: BufferFactory,
): PlatformBuffer {
    // A secure buffer wipes its whole backing on free, so no copy of the key lingers in a pooled buffer.
    val secret = native.secure(maxAllocationBytes = PRIVATE_KEY_PEM_MAX_BYTES.bytes)
    val scalar = secret.allocate(P256_PRIVATE_KEY_BYTES.bytes)
    try {
        keyPair.writePrivateKey(scalar)
        scalar.resetForRead()
        if (scalar.remaining() != P256_PRIVATE_KEY_BYTES) {
            malformed(KeyMaterialPart.PrivateKey, scalar)
        }
        val pkcs8 =
            Der
                .sequence(
                    Der.smallInteger(PKCS8_VERSION),
                    p256,
                    Der.octetString(
                        Der.sequence(
                            Der.smallInteger(EC_PRIVATE_KEY_VERSION),
                            Der.octetString(scalar),
                            Der.explicit(EC_PRIVATE_KEY_PUBLIC_KEY_TAG, Der.bitString(publicKey)),
                        ),
                    ),
                ).encode(secret)
        try {
            return pem("PRIVATE KEY", pkcs8, secret)
        } finally {
            pkcs8.freeNativeMemory()
        }
    } finally {
        scalar.freeNativeMemory()
    }
}

/** A GC-managed copy of the readable bytes, so it survives the native original being freed. */
internal fun ReadBuffer.managedCopy(): ReadBuffer {
    val copy = BufferFactory.Default.allocate(remaining().bytes)
    copyRemainingTo(copy)
    copy.resetForRead()
    return copy
}
