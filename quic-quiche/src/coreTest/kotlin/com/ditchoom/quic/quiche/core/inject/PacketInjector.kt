package com.ditchoom.quic.quiche.core.inject

import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.CloseFrame
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.Located
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.LongType
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.PacketKeys

/**
 * The packet injector: it rewrites a REAL quiche endpoint's datagrams in flight into the malformed
 * packets a conformance suite sends (RFC 9000 §7.4, §12.4, §17.2, §17.3.1, §18), sealed with the endpoint's own keys, so
 * the peer under test reads them as an endpoint that meant them. It also reads what the peer answers.
 *
 * Nothing here touches quiche: the keys are the client's NSS key log (`configLogKeys` + `connSetKeylogPath`, the shipped
 * engine has both) and the Initial keys the client's first Destination Connection ID gives (RFC 9001 §5.2), and the
 * crypto is [QuicPacketOpener]'s, written against the RFC with javax.crypto. The injector lives in `:quic-quiche-sim`,
 * which is never published (`checkSimNeverPublished`); a test reaches it through a test configuration only.
 *
 * [clientFlight] is the client's first datagrams, the ones carrying its ClientHello; [keyLog] is the client's key log
 * read so far (empty while only Initial packets are in play).
 */
class PacketInjector(
    clientFlight: List<ByteArray>,
    private val shortDcidLength: Int,
    private val keyLog: () -> String = { "" },
) {
    private val firstPackets: List<Pair<ByteArray, Located.Long>> =
        clientFlight.map { d ->
            d to
                (
                    QuicPacketOpener.locate(d, shortDcidLength).firstOrNull() as? Located.Long
                        ?: error("the client's first datagram does not start with a long header")
                )
        }

    /** The Destination Connection ID of the client's first Initial: the Initial keys of both directions derive from it. */
    val originalDcid: ByteArray = firstPackets.first().second.dcid

    private val clientScid: ByteArray = firstPackets.first().second.scid
    private val initialKeys = QuicPacketOpener.initialKeys(originalDcid)

    /** The ClientHello the client's first flight carries, its CRYPTO frames reassembled across the flight's Initial packets. */
    val clientHello: ByteArray by lazy {
        val chunks = mutableMapOf<Long, ByteArray>()
        for ((datagram, packet) in firstPackets) {
            require(packet.type == LongType.Initial) { "the client's first flight holds a ${packet.type} packet, not an Initial" }
            chunks.putAll(QuicPacketOpener.cryptoChunks(QuicPacketOpener.open(datagram, packet, initialKeys.first, -1).payload))
        }
        var next = 0L
        var hello = ByteArray(0)
        for ((offset, data) in chunks.toList().sortedBy { it.first }) {
            check(offset == next) { "the ClientHello's crypto stream has a gap or an overlap at $offset (expected $next)" }
            hello += data
            next += data.size
        }
        hello
    }

    /**
     * The client's first flight with its ClientHello replaced by [edit] of it, resealed in Initial packets that keep the
     * original packet numbers and each datagram's size (never under the 1200 bytes RFC 9000 §14.1 asks of a client's Initial).
     * [extraFrames] ride in the first packet, after its CRYPTO frame.
     */
    fun rewriteClientHello(
        extraFrames: ByteArray = ByteArray(0),
        edit: (ByteArray) -> ByteArray = { it },
    ): List<ByteArray> {
        val original = clientHello
        val rewritten = edit(original)
        val openedLengths =
            firstPackets.map { (datagram, packet) ->
                QuicPacketOpener.cryptoData(QuicPacketOpener.open(datagram, packet, initialKeys.first, -1).payload).size
            }
        val numbers = firstPackets.map { (datagram, packet) -> QuicPacketOpener.open(datagram, packet, initialKeys.first, -1).packetNumber }
        val out = mutableListOf<ByteArray>()
        var offset = 0
        for (i in firstPackets.indices) {
            val last = i == firstPackets.lastIndex
            val take = if (last) rewritten.size - offset else minOf(openedLengths[i], rewritten.size - offset)
            check(take >= 0) { "the rewritten ClientHello ends before its packet $i" }
            if (take == 0) break
            val frame =
                QuicWire.crypto(offset.toLong(), rewritten.copyOfRange(offset, offset + take)) +
                    if (i == 0) extraFrames else ByteArray(0)
            val target = maxOf(firstPackets[i].first.size, MIN_CLIENT_INITIAL)
            val overhead = INITIAL_FIXED_OVERHEAD + originalDcid.size + clientScid.size
            val padding = maxOf(0, target - overhead - frame.size)
            out +=
                QuicPacketOpener.sealInitial(
                    originalDcid,
                    clientScid,
                    numbers[i],
                    frame + QuicWire.padding(padding),
                    initialKeys.first,
                )
            offset += take
        }
        check(offset == rewritten.size) { "the rewritten ClientHello does not fit the client's ${firstPackets.size} Initial packets" }
        return out
    }

    /** [rewriteClientHello] with the transport parameters in the ClientHello replaced by [edit] of them. */
    fun rewriteTransportParameters(edit: (TransportParameters) -> TransportParameters): List<ByteArray> =
        rewriteClientHello(edit = { hello -> ClientHello.withTransportParameters(hello, edit(ClientHello.transportParameters(hello))) })

    /** A packet level the injector can rewrite in a datagram. */
    enum class Level(
        internal val secretLabel: String,
    ) {
        Handshake("CLIENT_HANDSHAKE_TRAFFIC_SECRET"),
        OneRtt("CLIENT_TRAFFIC_SECRET_0"),
    }

    /** What a rewrite changes in a packet: its reserved header bits (two bits, RFC 9000 §17.2, §17.3.1) and its frames. */
    class Edit(
        val reservedBits: Int = 0,
        val payload: (ByteArray) -> ByteArray = { it },
        /** Flip the last bit of the sealed packet's AEAD tag: a packet no key opens, which the peer drops. */
        val corrupt: Boolean = false,
    ) {
        init {
            require(reservedBits in 0..3) { "two reserved bits hold 0..3, not $reservedBits" }
        }
    }

    /**
     * [datagram] with its [level] packet opened with the client's keys, changed by [edit] and sealed again with the same
     * keys and packet number; packets coalesced beside it stay as they were.
     */
    fun reseal(
        datagram: ByteArray,
        level: Level,
        edit: Edit,
    ): ByteArray {
        val packets = QuicPacketOpener.locate(datagram, shortDcidLength)
        val packet =
            packets.firstOrNull {
                when (level) {
                    Level.Handshake -> it is Located.Long && it.type == LongType.Handshake
                    Level.OneRtt -> it is Located.Short
                }
            } ?: error("the datagram holds no $level packet: ${packets.map { it::class.simpleName }}")
        val secret = secrets()[level.secretLabel] ?: error("the client's key log holds no ${level.secretLabel} yet")
        val (keys, opened) = openWithAnySuite(datagram, packet, secret)
        val payload = edit.payload(opened.payload)
        val sealed =
            when (packet) {
                is Located.Long ->
                    QuicPacketOpener.sealHandshake(packet.dcid, packet.scid, opened.packetNumber, payload, keys, edit.reservedBits)
                is Located.Short ->
                    QuicPacketOpener.sealOneRtt(
                        datagram.copyOfRange(packet.start + 1, packet.pnOffset),
                        opened.packetNumber,
                        payload,
                        keys,
                        edit.reservedBits,
                    )
            }
        if (edit.corrupt) sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        return datagram.copyOfRange(0, packet.start) + sealed + datagram.copyOfRange(packet.end, datagram.size)
    }

    /** A CONNECTION_CLOSE the peer sent, and the packet level it sent it in. */
    data class Closed(
        val level: String,
        val frame: CloseFrame,
    )

    /**
     * Every CONNECTION_CLOSE in the peer's [datagrams], opened with the server's keys: its Initial keys, and its Handshake
     * and 1-RTT traffic secrets once the client's key log holds them. A packet that no key opens is skipped.
     */
    fun closesIn(datagrams: List<ByteArray>): List<Closed> {
        val secrets = secrets()
        val found = mutableListOf<Closed>()
        for (datagram in datagrams) {
            for (packet in QuicPacketOpener.locate(datagram, shortDcidLength)) {
                val (level, keyed) =
                    when {
                        packet is Located.Long && packet.type == LongType.Initial -> "Initial" to listOf(initialKeys.second)
                        packet is Located.Long && packet.type == LongType.Handshake ->
                            "Handshake" to suitesOf(secrets["SERVER_HANDSHAKE_TRAFFIC_SECRET"])
                        packet is Located.Short -> "1-RTT" to suitesOf(secrets["SERVER_TRAFFIC_SECRET_0"])
                        else -> continue
                    }
                val payload = keyed.firstNotNullOfOrNull { keys -> tryOpen(datagram, packet, keys) } ?: continue
                found += QuicPacketOpener.closeFrames(payload.payload).map { Closed(level, it) }
            }
        }
        return found
    }

    /** The packet types of the peer's [datagrams], as the unprotected headers say them. */
    fun levelsIn(datagrams: List<ByteArray>): List<String> =
        datagrams.flatMap { d ->
            QuicPacketOpener.locate(d, shortDcidLength).map { p ->
                when (p) {
                    is Located.Short -> "1-RTT"
                    is Located.Long -> p.type.name
                }
            }
        }

    private fun secrets(): Map<String, ByteArray> =
        keyLog()
            .lines()
            .filter { it.isNotBlank() }
            .associate { line ->
                val (label, _, secret) = line.trim().split(' ')
                label to ByteArray(secret.length / 2) { secret.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
            }

    private fun suitesOf(secret: ByteArray?): List<PacketKeys> =
        if (secret == null) emptyList() else QuicPacketOpener.Suite.entries.map { QuicPacketOpener.keys(it, secret) }

    private fun tryOpen(
        datagram: ByteArray,
        packet: Located,
        keys: PacketKeys,
    ): QuicPacketOpener.Opened? =
        try {
            QuicPacketOpener.open(datagram, packet, keys, -1)
        } catch (_: PacketNotOpened) {
            null
        }

    private fun openWithAnySuite(
        datagram: ByteArray,
        packet: Located,
        secret: ByteArray,
    ): Pair<PacketKeys, QuicPacketOpener.Opened> {
        for (suite in QuicPacketOpener.Suite.entries) {
            val keys = QuicPacketOpener.keys(suite, secret)
            tryOpen(datagram, packet, keys)?.let { return keys to it }
        }
        error("no QUIC v1 cipher suite opens the packet with the secret the key log gave")
    }

    private companion object {
        const val MIN_CLIENT_INITIAL = 1200

        /** A client Initial's header and tail around its payload, less the two connection ids: flags, version, two id lengths, a zero token length, a two-byte length, a four-byte packet number and the AEAD tag. */
        const val INITIAL_FIXED_OVERHEAD = 1 + 4 + 1 + 1 + 1 + 2 + 4 + 16
    }
}
