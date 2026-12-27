package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.toNativeData
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.P256KeyPair
import com.ditchoom.quic.PeerCertificateBackend
import com.ditchoom.quic.trust.PeerCertificateException
import com.ditchoom.quic.trust.PeerCertificateFailure
import com.ditchoom.transport.PlatformDetail
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

private const val P256_FIELD_BYTES = 32
private const val UNCOMPRESSED_POINT: Byte = 0x04

/** JVM/Android [PeerCertificateBackend]: JCA for keys and signatures, the module's SHA-256. */
internal object JcaPeerCertificateBackend : PeerCertificateBackend {
    override fun generateKeyPair(): P256KeyPair =
        try {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            JcaP256KeyPair(generator.generateKeyPair())
        } catch (e: GeneralSecurityException) {
            throw PeerCertificateException(PeerCertificateFailure.KeyGenerationFailed(PlatformDetail.Text(e.toString())), e)
        }

    override fun sha256(
        input: ReadBuffer,
        dest: WriteBuffer,
    ) = sha256Into(input, dest)
}

/** JCA keys cannot be wiped; [close] drops nothing and the pair is released when unreachable. */
private class JcaP256KeyPair(
    private val pair: KeyPair,
) : P256KeyPair {
    override fun writePublicKey(dest: WriteBuffer) {
        val point = (pair.public as ECPublicKey).w
        dest.writeByte(UNCOMPRESSED_POINT)
        writeFieldElement(point.affineX, dest)
        writeFieldElement(point.affineY, dest)
    }

    override fun writePrivateKey(dest: WriteBuffer) = writeFieldElement((pair.private as ECPrivateKey).s, dest)

    override fun sign(
        message: ReadBuffer,
        dest: WriteBuffer,
    ) {
        @Suppress("NoByteArrayInProd") // java.security.Signature.sign() returns the DER signature as byte[]
        val signature =
            try {
                val signer = Signature.getInstance("SHA256withECDSA")
                signer.initSign(pair.private)
                signer.update(message.toNativeData().byteBuffer)
                signer.sign()
            } catch (e: GeneralSecurityException) {
                throw PeerCertificateException(PeerCertificateFailure.SigningFailed(PlatformDetail.Text(e.toString())), e)
            }
        dest.writeBytes(signature)
    }

    override fun close() = Unit
}

/** [value] as exactly [P256_FIELD_BYTES] big-endian bytes; the intermediate array is zeroed. */
private fun writeFieldElement(
    value: BigInteger,
    dest: WriteBuffer,
) {
    @Suppress("NoByteArrayInProd") // java.math.BigInteger.toByteArray() is JCA's only export of an EC coordinate/scalar
    val twosComplement = value.toByteArray()
    val significant = twosComplement.size - (if (twosComplement[0].toInt() == 0) 1 else 0)
    repeat(P256_FIELD_BYTES - significant) { dest.writeByte(0) }
    dest.writeBytes(twosComplement, twosComplement.size - significant, significant)
    twosComplement.fill(0)
}
