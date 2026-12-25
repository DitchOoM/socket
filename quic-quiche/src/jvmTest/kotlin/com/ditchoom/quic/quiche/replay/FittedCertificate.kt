package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.PairSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * [env] with a certificate that makes the replayed server's first flight as long as the recorded one of [run]. No recording holds the
 * certificate, and need not: quiche opens its congestion window by the bytes acknowledged and probes its path by the bytes sent, so the length of
 * that flight is part of the course, and what is in it is not. A resumed handshake sends no certificate and keeps [env].
 */
internal suspend fun fittedTo(
    env: MigrationSimEnv,
    run: RecordedRun,
): MigrationSimEnv {
    val recorded = run.serverFlight
    if (run.opening.session == PairSession.Resumed || recorded !is ServerFlight.Of) return env
    var length = FIRST_LENGTH
    repeat(FITS) {
        val fitted = certified(env, length)
        when (val made = replayedServerFlight(fitted, run)) {
            ServerFlight.Unrecorded -> return env
            is ServerFlight.Of -> if (made.bytes == recorded.bytes) return fitted else length += recorded.bytes - made.bytes
        }
    }
    return certified(env, length)
}

internal fun certified(
    env: MigrationSimEnv,
    length: Int,
): MigrationSimEnv {
    val folder =
        File
            .createTempFile("replay", "certificate")
            .apply { delete() }
            .apply { mkdir() }
            .apply { deleteOnExit() }
    val chain = File(folder, "chain.crt").apply { deleteOnExit() }
    val key = File(folder, "chain.key").apply { deleteOnExit() }
    chain.writeText(pem("CERTIFICATE", certificateOf(length)))
    key.writeText(pem("PRIVATE KEY", KEYS.private.encoded))
    return MigrationSimEnv(env.api, chain.path, key.path, env.codec, env.draws, env.skips)
}

/** A key whose signatures all have one length, as an elliptic curve's do not, and whose certificate can be shorter than one of a P-256 key. */
private val KEYS: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair() }

/** A self-signed certificate [length] bytes long, filled up by a comment. */
internal fun certificateOf(length: Int): ByteArray {
    var fill = 0
    var made = selfSigned(fill)
    while (made.size < length) {
        fill += length - made.size
        made = selfSigned(fill)
        // A length field grew with the fill: one step back, and the next is a byte longer than asked at most.
        if (made.size > length) made = selfSigned(--fill).takeIf { it.size >= length } ?: return selfSigned(fill)
    }
    return made
}

private fun selfSigned(fill: Int): ByteArray {
    val algorithm = der(0x30, der(0x06, SHA256_WITH_RSA), der(0x05))
    val nobody = der(0x30)
    val comment = der(0x30, der(0x06, COMMENT), der(0x04, der(0x16, ByteArray(fill) { 'x'.code.toByte() })))
    val body =
        der(
            0x30,
            der(0xA0, der(0x02, byteArrayOf(2))),
            der(0x02, BigInteger.ONE.toByteArray()),
            algorithm,
            nobody,
            der(0x30, der(0x17, "200101000000Z".encodeToByteArray()), der(0x17, "491231235959Z".encodeToByteArray())),
            nobody,
            KEYS.public.encoded,
            der(0xA3, der(0x30, comment)),
        )
    val signature =
        Signature
            .getInstance("SHA256withRSA")
            .apply {
                initSign(KEYS.private)
                update(body)
            }.sign()
    return der(0x30, body, algorithm, der(0x03, byteArrayOf(0), signature))
}

private fun der(
    tag: Int,
    vararg parts: ByteArray,
): ByteArray {
    val out = ByteArrayOutputStream()
    val length = parts.sumOf { it.size }
    out.write(tag)
    when {
        length < 0x80 -> out.write(length)
        length < 0x100 -> out.write(byteArrayOf(0x81.toByte(), length.toByte()))
        else -> out.write(byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte()))
    }
    parts.forEach { out.write(it) }
    return out.toByteArray()
}

private fun pem(
    kind: String,
    bytes: ByteArray,
) = "-----BEGIN $kind-----\n${Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(bytes)}\n-----END $kind-----\n"

private val SHA256_WITH_RSA = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)

/** Netscape's comment, which no verifier reads. */
private val COMMENT = byteArrayOf(0x60, 0x86.toByte(), 0x48, 0x01, 0x86.toByte(), 0xF8.toByte(), 0x42, 0x01, 0x0D)

private const val KEY_BITS = 768
private const val FIRST_LENGTH = 400

/** A length is found in two; more are for a flight that takes a datagram more or less than the one before, with a header of its own. */
private const val FITS = 8
