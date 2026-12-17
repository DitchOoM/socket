package com.ditchoom.udp.proof

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey

/**
 * Just enough STUN (RFC 8489) for the proof that a protocol other than QUIC runs on a datagram link: the 20-byte header with
 * the magic cookie and a 96-bit transaction id, and the attributes a binding request and an ICE connectivity check carry.
 * It has no MESSAGE-INTEGRITY and no FINGERPRINT: the proof is about the link, the machine shape and the clock, and the
 * webrtc repository's own cores, which have both, are the protocol's reference.
 */
internal data class TxId(
    val high: Long,
    val low: Int,
)

internal class StunMsg(
    val type: Int,
    val tx: TxId,
    val attributes: Map<Int, ByteArray>,
)

@OptIn(InternalIoApi::class)
internal object MiniStun {
    const val MAGIC = 0x2112A442
    const val BINDING_REQUEST = 0x0001
    const val BINDING_SUCCESS = 0x0101
    const val USERNAME = 0x0006
    const val XOR_MAPPED_ADDRESS = 0x0020
    const val PRIORITY = 0x0024
    const val USE_CANDIDATE = 0x0025
    const val ICE_CONTROLLED = 0x8029
    const val ICE_CONTROLLING = 0x802A

    private fun padded(size: Int) = (size + 3) and 3.inv()

    fun encode(
        type: Int,
        tx: TxId,
        attributes: List<Pair<Int, ByteArray>>,
    ): ByteArray {
        var length = 0
        for ((_, value) in attributes) length += 4 + padded(value.size)
        val out = ByteArray(20 + length)
        var i = 0

        fun u16(v: Int) {
            out[i++] = (v shr 8).toByte()
            out[i++] = v.toByte()
        }

        fun u32(v: Int) {
            u16(v ushr 16)
            u16(v and 0xFFFF)
        }
        u16(type)
        u16(length)
        u32(MAGIC)
        u32((tx.high ushr 32).toInt())
        u32(tx.high.toInt())
        u32(tx.low)
        for ((t, value) in attributes) {
            u16(t)
            u16(value.size)
            value.copyInto(out, i)
            i += padded(value.size)
        }
        return out
    }

    /** The message in [bytes], or null when it is not a STUN message of this subset (a datagram that is not for this machine is dropped). */
    fun decode(bytes: ByteArray): StunMsg? {
        if (bytes.size < 20 || (bytes[0].toInt() and 0xC0) != 0) return null

        fun u16(at: Int) = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)

        fun u32(at: Int) = (u16(at) shl 16) or u16(at + 2)
        if (u16(2) != bytes.size - 20 || u32(4) != MAGIC) return null
        val tx = TxId((u32(8).toLong() shl 32) or (u32(12).toLong() and 0xFFFFFFFFL), u32(16))
        val attributes = LinkedHashMap<Int, ByteArray>()
        var at = 20
        while (at + 4 <= bytes.size) {
            val size = u16(at + 2)
            if (at + 4 + size > bytes.size) return null
            attributes[u16(at)] = bytes.copyOfRange(at + 4, at + 4 + size)
            at += 4 + padded(size)
        }
        return StunMsg(u16(0), tx, attributes)
    }

    /** XOR-MAPPED-ADDRESS (RFC 8489 section 14.2) for [address], masked with the cookie and, for IPv6, the transaction id. */
    fun xorMapped(
        address: PeerKey,
        tx: TxId,
    ): ByteArray {
        val raw = rawAddress(address)
        val mask = mask(tx)
        val out = ByteArray(4 + raw.size)
        out[1] = if (address.family == PeerFamily.V4) 1 else 2
        val port = address.port xor (MAGIC ushr 16)
        out[2] = (port shr 8).toByte()
        out[3] = port.toByte()
        for (i in raw.indices) out[4 + i] = (raw[i].toInt() xor mask[i].toInt()).toByte()
        return out
    }

    fun parseXorMapped(
        value: ByteArray,
        tx: TxId,
    ): PeerKey? {
        if (value.size < 8) return null
        val port = (((value[2].toInt() and 0xFF) shl 8) or (value[3].toInt() and 0xFF)) xor (MAGIC ushr 16)
        val mask = mask(tx)
        val raw = ByteArray(value.size - 4) { (value[4 + it].toInt() xor mask[it].toInt()).toByte() }
        return when {
            value[1].toInt() == 1 && raw.size == 4 -> PeerKey.v4(port, word(raw, 0, 4))
            value[1].toInt() == 2 && raw.size == 16 -> PeerKey.v6(port, word(raw, 0, 8), word(raw, 8, 8))
            else -> null
        }
    }

    private fun rawAddress(address: PeerKey): ByteArray =
        when (address.family) {
            PeerFamily.V4 -> ByteArray(4) { (address.lo ushr (8 * (3 - it))).toByte() }
            PeerFamily.V6 -> ByteArray(16) { ((if (it < 8) address.hi else address.lo) ushr (8 * (7 - it % 8))).toByte() }
            PeerFamily.Unknown -> error("no address to map")
        }

    private fun mask(tx: TxId): ByteArray {
        val out = ByteArray(16)
        for (i in 0 until 4) out[i] = (MAGIC ushr (8 * (3 - i))).toByte()
        for (i in 0 until 8) out[4 + i] = (tx.high ushr (8 * (7 - i))).toByte()
        for (i in 0 until 4) out[12 + i] = (tx.low ushr (8 * (3 - i))).toByte()
        return out
    }

    private fun word(
        bytes: ByteArray,
        from: Int,
        count: Int,
    ): Long {
        var value = 0L
        for (i in from until from + count) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        return value
    }

    fun u32(value: Int): ByteArray = ByteArray(4) { (value ushr (8 * (3 - it))).toByte() }

    fun u64(value: Long): ByteArray = ByteArray(8) { (value ushr (8 * (7 - it))).toByte() }

    fun text(value: String): ByteArray = value.encodeToByteArray()
}
