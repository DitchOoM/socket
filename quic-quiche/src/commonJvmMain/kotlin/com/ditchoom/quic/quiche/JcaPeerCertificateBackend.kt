package com.ditchoom.quic.quiche

import com.ditchoom.transport.PlatformDetail
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.toNativeData
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.P256KeyPair
import com.ditchoom.quic.PeerCertificateBackend
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forEach
import com.ditchoom.quic.quiche.core.edge.OnSetupLane
import com.ditchoom.quic.quiche.core.ready.SetupLaneProof
import com.ditchoom.quic.trust.PeerCertificateException
import com.ditchoom.quic.trust.PeerCertificateFailure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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

/** JVM/Android [PeerCertificateBackend]: JCA for keys and signatures, the module's SHA-256, `java.io` files. */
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

    override suspend fun <R> withPemFiles(
        certificatePem: ReadBuffer,
        privateKeyPem: ReadBuffer,
        block: suspend (QuicTlsConfig) -> R,
    ): R {
        // The files are written and removed on the setup lane, never on the caller's thread, which may be a main thread.
        // Each file is recorded as the lane creates it, where the lane removes it: a write that fails, or a caller cancelled
        // while the lane writes, whose resume is discarded, still removes every file that was made.
        val written = WrittenPemFiles()
        try {
            val tls =
                OnSetupLane.run {
                    val certificate = written.write(this, "ditchoom-peer-cert", certificatePem)
                    val key = written.write(this, "ditchoom-peer-key", privateKeyPem)
                    QuicTlsConfig(certChainPath = certificate.absolutePath, privKeyPath = key.absolutePath)
                }
            return block(tls)
        } finally {
            withContext(NonCancellable) { OnSetupLane.run { written.removeAll(this) } }
        }
    }

    /** The PEM files one call made, touched only on the setup lane: each is recorded as it is created, before any write. */
    private class WrittenPemFiles {
        private val files = ArrayList<File>(2)

        fun write(
            lane: SetupLaneProof,
            prefix: String,
            content: ReadBuffer,
        ): File {
            val file = lane.createPemFile(prefix).also { files += it }
            lane.writeInto(file, content)
            return file
        }

        fun removeAll(lane: SetupLaneProof) = files.forEach { lane.removePemFile(it) }
    }

    private fun SetupLaneProof.createPemFile(prefix: String): File =
        try {
            createOwnerOnlyTempFile(prefix)
        } catch (e: IOException) {
            throw PeerCertificateException(PeerCertificateFailure.PemFilesFailed(PlatformDetail.Text(e.toString())), e)
        }

    /** Writes [content] into [file]; a write that fails, however, leaves [file] to the call's removal. */
    private fun SetupLaneProof.writeInto(
        file: File,
        content: ReadBuffer,
    ) {
        try {
            FileOutputStream(file).use { out ->
                val bytes = content.toNativeData().byteBuffer
                while (bytes.hasRemaining()) out.channel.write(bytes)
            }
        } catch (e: IOException) {
            throw PeerCertificateException(PeerCertificateFailure.PemFilesFailed(PlatformDetail.Text(e.toString())), e)
        }
    }
}

/**
 * Deletes [file] now or, when the platform refuses (Windows keeps a file another process holds open, a
 * virus scanner say), when the JVM exits: the key must never outlive the process.
 */
private fun SetupLaneProof.removePemFile(file: File) {
    if (!file.delete() && file.exists()) file.deleteOnExit()
}

/** An empty file only the current user can read or write, created that way (never widened, then narrowed). */
internal expect fun SetupLaneProof.createOwnerOnlyTempFile(prefix: String): File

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
