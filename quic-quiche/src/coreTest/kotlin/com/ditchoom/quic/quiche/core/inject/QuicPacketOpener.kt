package com.ditchoom.quic.quiche.core.inject

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.Aad
import com.ditchoom.buffer.crypto.Aead
import com.ditchoom.buffer.crypto.AesEcb
import com.ditchoom.buffer.crypto.AesEcbKey
import com.ditchoom.buffer.crypto.AesGcmKey
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.Hkdf
import com.ditchoom.buffer.crypto.Info
import com.ditchoom.buffer.crypto.Salt
import com.ditchoom.buffer.crypto.VerificationFailed
import com.ditchoom.buffer.crypto.aesEcb
import com.ditchoom.buffer.crypto.aesGcm

/** No key of the suite opened the packet: its AEAD tag did not verify (RFC 9001 §5.3). */
class PacketNotOpened : Exception("the packet's AEAD tag did not verify under these keys")

/**
 * RFC 9001 packet protection, written against the RFC with `buffer-crypto` (AEAD, AES-ECB header protection, HKDF) and
 * nothing of quiche's, in common code: enough to open the QUIC v1 packets a replay trace recorded, given the secrets an
 * NSS key log holds, and to seal the packets a test writes as a peer. Runs wherever the engine does: JVM, Android, Apple,
 * Linux.
 *
 * Only the AES-128-GCM suite (TLS_AES_128_GCM_SHA256, which quiche negotiates unless asked otherwise) is written.
 *
 * TODO(buffer-crypto): ChaCha20-Poly1305 (0x1303) needs ChaCha header protection (RFC 9001 §5.4.4), which is the raw
 * ChaCha20 keystream block at a caller-chosen counter taken from the sample; `ChaChaPolyKey` offers only the AEAD, so
 * `ChaCha20Block(key, counter, nonce)` is the missing primitive. AES-256-GCM-SHA384 (0x1302) wants only the wiring
 * (`HkdfSha384`), left until a row needs it. Until then a server that negotiates either suite fails loudly in [Suite.of].
 */
object QuicPacketOpener {
    /** The TLS 1.3 cipher suites QUIC v1 uses (RFC 9001 §5.3) that [QuicPacketOpener] can protect packets for. */
    enum class Suite(
        val id: Int,
        val keyLength: Int,
    ) {
        Aes128GcmSha256(0x1301, 16),
        ;

        companion object {
            fun of(id: Int): Suite =
                entries.firstOrNull { it.id == id }
                    ?: throw AssertionError(
                        "cipher suite 0x${id.toString(16)} is not one the injector protects packets for " +
                            "(AES-128-GCM only; ChaCha header protection needs a raw ChaCha20 block from buffer-crypto)",
                    )
        }
    }

    class PacketKeys(
        val suite: Suite,
        val key: ByteArray,
        val iv: ByteArray,
        val hp: ByteArray,
    )

    /** The keys one direction of one packet number space uses, from its traffic secret (RFC 9001 §5.1). */
    fun keys(
        suite: Suite,
        secret: ByteArray,
    ): PacketKeys =
        PacketKeys(
            suite,
            expandLabel(secret, "quic key", suite.keyLength),
            expandLabel(secret, "quic iv", 12),
            expandLabel(secret, "quic hp", suite.keyLength),
        )

    /** Client and server Initial keys, from the client's original Destination Connection ID (RFC 9001 §5.2). */
    fun initialKeys(dcid: ByteArray): Pair<PacketKeys, PacketKeys> {
        val suite = Suite.Aes128GcmSha256
        val initialSecret = extract(INITIAL_SALT_V1, dcid)
        return keys(suite, expandLabel(initialSecret, "client in", HASH_LENGTH)) to
            keys(suite, expandLabel(initialSecret, "server in", HASH_LENGTH))
    }

    /** Where one QUIC packet sits in a datagram. */
    sealed interface Located {
        val start: Int
        val end: Int

        data class Long(
            val type: LongType,
            override val start: Int,
            val pnOffset: Int,
            override val end: Int,
            val dcid: ByteArray,
            val scid: ByteArray,
        ) : Located

        data class Short(
            override val start: Int,
            val pnOffset: Int,
            override val end: Int,
        ) : Located
    }

    enum class LongType { Initial, ZeroRtt, Handshake, Retry }

    /**
     * Every packet coalesced into [datagram] (RFC 9000 §12.2); a short header runs to its end, and zero
     * bytes after the last long header are datagram padding, not a packet (§14.1).
     */
    fun locate(
        datagram: ByteArray,
        shortHeaderDcidLength: Int,
    ): List<Located> {
        val found = mutableListOf<Located>()
        var at = 0
        while (at < datagram.size) {
            if ((at until datagram.size).all { datagram[it].toInt() == 0 }) break
            val first = datagram[at].toInt() and 0xff
            if (first and 0x80 == 0) {
                found += Located.Short(at, at + 1 + shortHeaderDcidLength, datagram.size)
                break
            }
            val type = LongType.entries[(first shr 4) and 0x03]
            var p = at + 5
            val dcid = datagram.copyOfRange(p + 1, p + 1 + datagram[p])
            p += 1 + dcid.size
            val scid = datagram.copyOfRange(p + 1, p + 1 + datagram[p])
            p += 1 + scid.size
            if (type == LongType.Retry) {
                found += Located.Long(type, at, p, datagram.size, dcid, scid)
                break
            }
            if (type == LongType.Initial) {
                val (tokenLength, n) = varint(datagram, p)
                p += n + tokenLength.toInt()
            }
            val (length, n) = varint(datagram, p)
            p += n
            found += Located.Long(type, at, p, p + length.toInt(), dcid, scid)
            at = p + length.toInt()
        }
        return found
    }

    class Opened(
        val packetNumber: Long,
        val payload: ByteArray,
    )

    /**
     * Remove header protection and open the AEAD (RFC 9001 §5.3–5.4). [largestSeen] is the largest packet
     * number already opened in this space and direction, for packet number recovery (RFC 9000 §A.3).
     * Throws [PacketNotOpened] when [keys] are not the ones that sealed the packet.
     */
    fun open(
        datagram: ByteArray,
        packet: Located,
        keys: PacketKeys,
        largestSeen: Long,
    ): Opened {
        val pnOffset =
            when (packet) {
                is Located.Long -> packet.pnOffset
                is Located.Short -> packet.pnOffset
            }
        val mask = headerProtectionMask(keys, datagram.copyOfRange(pnOffset + 4, pnOffset + 20))
        val header = datagram.copyOfRange(packet.start, pnOffset + 4)
        header[0] = (header[0].toInt() xor (mask[0].toInt() and if (packet is Located.Long) 0x0f else 0x1f)).toByte()
        val pnLength = (header[0].toInt() and 0x03) + 1
        var truncated = 0L
        for (i in 0 until pnLength) {
            val at = pnOffset - packet.start + i
            header[at] = (header[at].toInt() xor mask[1 + i].toInt()).toByte()
            truncated = (truncated shl 8) or (header[at].toLong() and 0xff)
        }
        val packetNumber = decodePacketNumber(largestSeen, truncated, pnLength * 8)
        val aad = header.copyOfRange(0, pnOffset - packet.start + pnLength)
        val nonce = keys.iv.copyOf()
        for (i in 0 until 8) {
            nonce[nonce.size - 1 - i] = (nonce[nonce.size - 1 - i].toInt() xor (packetNumber ushr (8 * i)).toInt()).toByte()
        }
        val sealed = datagram.copyOfRange(pnOffset + pnLength, packet.end)
        return Opened(packetNumber, open(keys, nonce, aad, sealed))
    }

    /** A sealed Initial packet from [scid] to [dcid], with no token, carrying [payload] as packet number [packetNumber] (RFC 9000 §17.2.2). */
    fun sealInitial(
        dcid: ByteArray,
        scid: ByteArray,
        packetNumber: Long,
        payload: ByteArray,
        keys: PacketKeys,
        reservedBits: Int = 0,
    ): ByteArray {
        val length = SEALED_PN_LENGTH + payload.size + AEAD_TAG_LENGTH
        val header =
            byteArrayOf((0xC0 or (reservedBits shl 2) or (SEALED_PN_LENGTH - 1)).toByte(), 0, 0, 0, 1, dcid.size.toByte()) + dcid +
                byteArrayOf(scid.size.toByte()) + scid + byteArrayOf(0, (0x40 or (length shr 8)).toByte(), length.toByte())
        return seal(header, packetNumber, payload, keys, 0x0f)
    }

    /** A sealed Handshake packet from [scid] to [dcid] carrying [payload] as packet number [packetNumber] (RFC 9000 §17.2.4). */
    fun sealHandshake(
        dcid: ByteArray,
        scid: ByteArray,
        packetNumber: Long,
        payload: ByteArray,
        keys: PacketKeys,
        reservedBits: Int = 0,
    ): ByteArray {
        val length = SEALED_PN_LENGTH + payload.size + AEAD_TAG_LENGTH
        val header =
            byteArrayOf((0xE0 or (reservedBits shl 2) or (SEALED_PN_LENGTH - 1)).toByte(), 0, 0, 0, 1, dcid.size.toByte()) + dcid +
                byteArrayOf(scid.size.toByte()) + scid + byteArrayOf((0x40 or (length shr 8)).toByte(), length.toByte())
        return seal(header, packetNumber, payload, keys, 0x0f)
    }

    /** A sealed 0-RTT packet from [scid] to [dcid] carrying [payload] as packet number [packetNumber] (RFC 9000 §17.2.3). */
    fun sealZeroRtt(
        dcid: ByteArray,
        scid: ByteArray,
        packetNumber: Long,
        payload: ByteArray,
        keys: PacketKeys,
        reservedBits: Int = 0,
    ): ByteArray {
        val length = SEALED_PN_LENGTH + payload.size + AEAD_TAG_LENGTH
        val header =
            byteArrayOf((0xD0 or (reservedBits shl 2) or (SEALED_PN_LENGTH - 1)).toByte(), 0, 0, 0, 1, dcid.size.toByte()) + dcid +
                byteArrayOf(scid.size.toByte()) + scid + byteArrayOf((0x40 or (length shr 8)).toByte(), length.toByte())
        return seal(header, packetNumber, payload, keys, 0x0f)
    }

    /** A sealed 1-RTT packet to [dcid], key phase 0, carrying [payload] as packet number [packetNumber] (RFC 9000 §17.3.1). */
    fun sealOneRtt(
        dcid: ByteArray,
        packetNumber: Long,
        payload: ByteArray,
        keys: PacketKeys,
        reservedBits: Int = 0,
    ): ByteArray =
        seal(byteArrayOf((0x40 or (reservedBits shl 3) or (SEALED_PN_LENGTH - 1)).toByte()) + dcid, packetNumber, payload, keys, 0x1f)

    /** [header] then a [SEALED_PN_LENGTH]-byte packet number, the AEAD over [payload], and header protection (RFC 9001 §5.3–5.4). */
    private fun seal(
        header: ByteArray,
        packetNumber: Long,
        payload: ByteArray,
        keys: PacketKeys,
        firstByteMask: Int,
    ): ByteArray {
        val pnOffset = header.size
        val aad = header + ByteArray(SEALED_PN_LENGTH) { (packetNumber ushr (8 * (SEALED_PN_LENGTH - 1 - it))).toByte() }
        val nonce = keys.iv.copyOf()
        for (i in 0 until 8) {
            nonce[nonce.size - 1 - i] = (nonce[nonce.size - 1 - i].toInt() xor (packetNumber ushr (8 * i)).toInt()).toByte()
        }
        val packet = aad + seal(keys, nonce, aad, payload)
        val mask = headerProtectionMask(keys, packet.copyOfRange(pnOffset + 4, pnOffset + 20))
        packet[0] = (packet[0].toInt() xor (mask[0].toInt() and firstByteMask)).toByte()
        for (i in 0 until SEALED_PN_LENGTH) packet[pnOffset + i] = (packet[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
        return packet
    }

    /** The data of the CRYPTO frames at the front of an Initial or Handshake payload, in offset order. */
    fun cryptoData(payload: ByteArray): ByteArray = cryptoChunks(payload).values.fold(ByteArray(0)) { acc, chunk -> acc + chunk }

    /** The CRYPTO frames at the front of an Initial or Handshake payload, by their offset in the crypto stream. */
    fun cryptoChunks(payload: ByteArray): Map<Long, ByteArray> {
        val chunks = mutableMapOf<Long, ByteArray>()
        var p = 0
        while (p < payload.size) {
            when (val type = payload[p].toInt() and 0xff) {
                0x00, 0x01 -> p += 1 // PADDING, PING
                0x02, 0x03 -> p = skipAck(payload, p, type)
                0x06 -> { // CRYPTO: offset, length, data
                    p += 1
                    val (offset, a) = varint(payload, p)
                    p += a
                    val (length, b) = varint(payload, p)
                    p += b
                    chunks[offset] = payload.copyOfRange(p, p + length.toInt())
                    p += length.toInt()
                }
                else -> break
            }
        }
        return chunks.toList().sortedBy { it.first }.toMap()
    }

    /**
     * The `stateless_reset_token` transport parameter (RFC 9000 §18.2, id 0x02) in the server's EncryptedExtensions at the
     * start of [handshake], the server's Handshake-space crypto stream; null when the server sent none.
     */
    fun statelessResetTokenParameter(handshake: ByteArray): ByteArray? {
        check(handshake[0].toInt() == ENCRYPTED_EXTENSIONS) { "not EncryptedExtensions: handshake type ${handshake[0]}" }
        var p = 4 + 2 // handshake type and 24-bit length, then the extensions' 16-bit length
        while (p + 4 <= handshake.size) {
            val type = u16(handshake, p)
            val length = u16(handshake, p + 2)
            p += 4
            if (type == QUIC_TRANSPORT_PARAMETERS) {
                var q = p
                while (q < p + length) {
                    val (id, a) = varint(handshake, q)
                    q += a
                    val (size, b) = varint(handshake, q)
                    q += b
                    if (id == STATELESS_RESET_TOKEN_PARAMETER) return handshake.copyOfRange(q, q + size.toInt())
                    q += size.toInt()
                }
                return null
            }
            p += length
        }
        return null
    }

    /**
     * The stateless reset tokens of the NEW_CONNECTION_ID frames (RFC 9000 §19.15) in a 1-RTT [payload]. Walks every
     * frame RFC 9000 §19 and RFC 9221 define, and fails on any other, so a token is never missed for a frame skipped.
     */
    fun newConnectionIdTokens(payload: ByteArray): List<ByteArray> = scanFrames(payload).tokens

    /** A CONNECTION_CLOSE frame (RFC 9000 §19.19): [application] for type 0x1d, the code, the frame type it blames (0 for an application close) and its reason. */
    data class CloseFrame(
        val application: Boolean,
        val code: Long,
        val frameType: Long,
        val reason: String,
    )

    /** The CONNECTION_CLOSE frames in a payload; walks every frame as [newConnectionIdTokens] does, and fails on any other. */
    fun closeFrames(payload: ByteArray): List<CloseFrame> = scanFrames(payload).closes

    /** Where the crypto stream ends after every CRYPTO frame of [payload] (offset plus length, the largest); 0 with none. Walks every frame, as [closeFrames] does. */
    fun cryptoEnd(payload: ByteArray): Long = scanFrames(payload).cryptoEnd

    private class Scanned(
        val tokens: List<ByteArray>,
        val closes: List<CloseFrame>,
        val cryptoEnd: Long,
    )

    private fun scanFrames(payload: ByteArray): Scanned {
        var cryptoEnd = 0L
        val tokens = mutableListOf<ByteArray>()
        val closes = mutableListOf<CloseFrame>()
        var p = 0

        fun skipVarints(count: Int) = repeat(count) { p += varint(payload, p).second }

        fun skipLengthPrefixed() {
            val (length, n) = varint(payload, p)
            p += n + length.toInt()
        }
        while (p < payload.size) {
            val type = payload[p].toInt() and 0xff
            if (type == 0x02 || type == 0x03) {
                p = skipAck(payload, p, type)
                continue
            }
            p += 1
            when (type) {
                0x00, 0x01, 0x1e -> Unit // PADDING, PING, HANDSHAKE_DONE
                0x04 -> skipVarints(3) // RESET_STREAM
                0x05 -> skipVarints(2) // STOP_SENDING
                0x06 -> { // CRYPTO
                    val (offset, a) = varint(payload, p)
                    val (length, b) = varint(payload, p + a)
                    cryptoEnd = maxOf(cryptoEnd, offset + length)
                    p += a + b + length.toInt()
                }
                0x07 -> skipLengthPrefixed() // NEW_TOKEN
                in 0x08..0x0f -> { // STREAM: id, then an offset and a length when its bits say so, else to the end
                    skipVarints(1)
                    if (type and 0x04 != 0) skipVarints(1)
                    if (type and 0x02 != 0) skipLengthPrefixed() else p = payload.size
                }
                0x10, 0x12, 0x13, 0x14, 0x16, 0x17, 0x19 -> skipVarints(1)
                0x11, 0x15 -> skipVarints(2)
                0x18 -> { // NEW_CONNECTION_ID: sequence, retire prior to, a length byte, the id, then the 16-byte token
                    skipVarints(2)
                    p += 1 + (payload[p].toInt() and 0xff)
                    tokens += payload.copyOfRange(p, p + RESET_TOKEN_LENGTH)
                    p += RESET_TOKEN_LENGTH
                }
                0x1a, 0x1b -> p += 8 // PATH_CHALLENGE, PATH_RESPONSE
                0x1c, 0x1d -> { // CONNECTION_CLOSE: code, then (transport only) the frame type, then the reason
                    val (code, a) = varint(payload, p)
                    p += a
                    var blamed = 0L
                    if (type == 0x1c) {
                        val (frame, b) = varint(payload, p)
                        p += b
                        blamed = frame
                    }
                    val (length, c) = varint(payload, p)
                    p += c
                    closes += CloseFrame(type == 0x1d, code, blamed, payload.decodeToString(p, p + length.toInt()))
                    p += length.toInt()
                }
                0x30 -> p = payload.size // DATAGRAM to the end
                0x31 -> skipLengthPrefixed() // DATAGRAM with a length
                else -> throw AssertionError("frame type 0x${type.toString(16)} at $p: not one this reader walks")
            }
        }
        return Scanned(tokens, closes, cryptoEnd)
    }

    /** Past the ACK frame of [type] at [at]: largest, delay, range count, first range, the ranges, and ECN counts for 0x03. */
    private fun skipAck(
        payload: ByteArray,
        at: Int,
        type: Int,
    ): Int {
        var p = at + 1
        repeat(2) { p += varint(payload, p).second }
        val (ranges, n) = varint(payload, p)
        p += n
        p += varint(payload, p).second
        repeat(ranges.toInt() * 2) { p += varint(payload, p).second }
        if (type == 0x03) repeat(3) { p += varint(payload, p).second }
        return p
    }

    private fun u16(
        bytes: ByteArray,
        at: Int,
    ): Int = ((bytes[at].toInt() and 0xff) shl 8) or (bytes[at + 1].toInt() and 0xff)

    /** The 32-byte random of the ClientHello or ServerHello at the start of [handshake] (RFC 8446 §4.1.2). */
    fun helloRandom(handshake: ByteArray): ByteArray = handshake.copyOfRange(6, 38)

    /** The cipher suite a ServerHello at the start of [handshake] selected (RFC 8446 §4.1.3). */
    fun serverHelloSuite(handshake: ByteArray): Suite {
        check(handshake[0].toInt() == 2) { "not a ServerHello: handshake type ${handshake[0]}" }
        val suiteAt = 38 + 1 + handshake[38]
        return Suite.of(((handshake[suiteAt].toInt() and 0xff) shl 8) or (handshake[suiteAt + 1].toInt() and 0xff))
    }

    private fun headerProtectionMask(
        keys: PacketKeys,
        sample: ByteArray,
    ): ByteArray {
        val ecb = (CryptoCapabilities.aesEcb as? AesEcb.Blocking)?.ops ?: error("this platform has no AES-ECB in buffer-crypto")
        return AesEcbKey.of(buffer(keys.hp)).use { key -> ecb.encryptBlock(key, buffer(sample)).readAll() }
    }

    private fun aesGcm() =
        (CryptoCapabilities.aesGcm as? Aead.Blocking)?.ops ?: error("this platform has no blocking AES-GCM in buffer-crypto")

    /** The packet AEAD sealing [input]: ciphertext then the 16-byte tag. */
    private fun seal(
        keys: PacketKeys,
        nonce: ByteArray,
        aad: ByteArray,
        input: ByteArray,
    ): ByteArray =
        AesGcmKey.of(buffer(keys.key)).use { key ->
            aesGcm().sealWithNonceBlocking(key, buffer(nonce), buffer(input), Aad.Of(buffer(aad))).readAll()
        }

    /** The packet AEAD opening [input] (ciphertext then tag); [PacketNotOpened] when the tag does not verify. */
    private fun open(
        keys: PacketKeys,
        nonce: ByteArray,
        aad: ByteArray,
        input: ByteArray,
    ): ByteArray =
        try {
            AesGcmKey.of(buffer(keys.key)).use { key ->
                aesGcm().openWithNonceBlocking(buffer(nonce), buffer(input), key, Aad.Of(buffer(aad))).readAll()
            }
        } catch (_: VerificationFailed) {
            throw PacketNotOpened()
        }

    private fun buffer(bytes: ByteArray): ReadBuffer = BufferFactory.Default.wrap(bytes)

    private fun ReadBuffer.readAll(): ByteArray = readByteArray(remaining())

    private fun decodePacketNumber(
        largest: Long,
        truncated: Long,
        bits: Int,
    ): Long {
        val expected = largest + 1
        val window = 1L shl bits
        val half = window / 2
        val candidate = (expected and (window - 1).inv()) or truncated
        return when {
            candidate <= expected - half && candidate < (1L shl 62) - window -> candidate + window
            candidate > expected + half && candidate >= window -> candidate - window
            else -> candidate
        }
    }

    /** HKDF-Expand-Label with an empty context (RFC 8446 §7.1), over HKDF-SHA256. */
    private fun expandLabel(
        secret: ByteArray,
        label: String,
        length: Int,
    ): ByteArray {
        val fullLabel = "tls13 $label".encodeToByteArray()
        val info = byteArrayOf((length shr 8).toByte(), length.toByte(), fullLabel.size.toByte()) + fullLabel + byteArrayOf(0)
        val out = BufferFactory.Default.allocate(length.bytes)
        Hkdf.expandInto(buffer(secret), Info.Of(buffer(info)), length, out)
        out.resetForRead()
        return out.readAll()
    }

    /** HKDF-Extract (RFC 5869 §2.2) over SHA-256: the pseudo-random key of [salt] and [ikm]. */
    private fun extract(
        salt: ByteArray,
        ikm: ByteArray,
    ): ByteArray {
        val out = BufferFactory.Default.allocate(HASH_LENGTH.bytes)
        Hkdf.extractInto(Salt.Of(buffer(salt)), buffer(ikm), out)
        out.resetForRead()
        return out.readAll()
    }

    /** A QUIC variable-length integer at [at] (RFC 9000 §16): its value and encoded length. */
    private fun varint(
        bytes: ByteArray,
        at: Int,
    ): Pair<Long, Int> {
        val length = 1 shl ((bytes[at].toInt() and 0xff) shr 6)
        var value = (bytes[at].toLong() and 0x3f)
        for (i in 1 until length) value = (value shl 8) or (bytes[at + i].toLong() and 0xff)
        return value to length
    }

    /** A stateless reset token's length, and the trailing bytes of a stateless reset that carry it (RFC 9000 §10.3). */
    const val RESET_TOKEN_LENGTH = 16

    private const val ENCRYPTED_EXTENSIONS = 8
    private const val QUIC_TRANSPORT_PARAMETERS = 0x39
    private const val STATELESS_RESET_TOKEN_PARAMETER = 0x02L
    private const val HASH_LENGTH = 32
    private const val SEALED_PN_LENGTH = 4
    private const val AEAD_TAG_LENGTH = 16

    private val INITIAL_SALT_V1 =
        ByteArray(20) { "38762cf7f55934b34d179ae6a4c80cadccbb7f0a".substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}
