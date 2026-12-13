package com.ditchoom.quic.quiche

import com.ditchoom.quic.fold
import com.ditchoom.quic.quiche.core.inject.PacketNotOpened
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener

/**
 * Opens a client-vantage trace's datagrams with a key log's secrets, packet by packet. A received datagram no key opens
 * is a stateless reset (RFC 9000 §10.3.1) when it is a short header whose last 16 bytes are a token the server issued:
 * its `stateless_reset_token` transport parameter, or one of its NEW_CONNECTION_ID frames, both read from what opened.
 */
internal class TraceDecryption(
    private val sent: List<ByteArray>,
    private val received: List<ByteArray>,
    private val secrets: Map<String, ByteArray>,
    echoPayload: String,
) {
    data class Report(
        val clientHelloRandom: String,
        val suite: QuicPacketOpener.Suite,
        val opened: Map<String, Int>,
        val failures: List<String>,
        val statelessResets: Int,
        val clientPlaintextHasPayload: Boolean,
        val serverPlaintextHasPayload: Boolean,
    )

    private val opened = mutableMapOf<String, Int>()
    private val failures = mutableListOf<String>()
    private val unopened = mutableListOf<Unopened>()
    private val serverHandshakeCrypto = sortedMapOf<Long, ByteArray>()
    private val issuedTokens = mutableListOf<ByteArray>()

    /** A packet no key opened: a failure, unless it is a stateless reset. */
    private class Unopened(
        val key: String,
        val index: Int,
        val datagram: ByteArray,
        val packet: QuicPacketOpener.Located,
    )

    private val largest = mutableMapOf<String, Long>()
    private val payload = echoPayload.encodeToByteArray()

    fun run(): Report {
        val clientInitial = QuicPacketOpener.locate(sent.first(), 0).first() as QuicPacketOpener.Located.Long
        val (clientInitialKeys, serverInitialKeys) = QuicPacketOpener.initialKeys(clientInitial.dcid)
        val clientHello =
            QuicPacketOpener.cryptoData(QuicPacketOpener.open(sent.first(), clientInitial, clientInitialKeys, -1).payload)
        // Each side's short-header DCID is the SCID the other side chose in its long headers.
        val (serverDatagram, serverInitial) =
            received.firstNotNullOf { datagram ->
                (QuicPacketOpener.locate(datagram, 0).firstOrNull() as? QuicPacketOpener.Located.Long)?.let { datagram to it }
            }
        val serverHello =
            QuicPacketOpener.cryptoData(QuicPacketOpener.open(serverDatagram, serverInitial, serverInitialKeys, -1).payload)
        val suite = QuicPacketOpener.serverHelloSuite(serverHello)

        fun keysFor(label: String) = QuicPacketOpener.keys(suite, secrets[label] ?: throw AssertionError("the key log has no $label"))
        val client =
            mapOf(
                "Initial" to clientInitialKeys,
                "Handshake" to keysFor("CLIENT_HANDSHAKE_TRAFFIC_SECRET"),
                "1-RTT" to keysFor("CLIENT_TRAFFIC_SECRET_0"),
            )
        val server =
            mapOf(
                "Initial" to serverInitialKeys,
                "Handshake" to keysFor("SERVER_HANDSHAKE_TRAFFIC_SECRET"),
                "1-RTT" to keysFor("SERVER_TRAFFIC_SECRET_0"),
            )
        val clientHasPayload = openAll("client", sent, serverInitial.scid.size, client)
        val serverHasPayload = openAll("server", received, clientInitial.scid.size, server)
        val handshake = serverHandshakeCrypto.values.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
        QuicPacketOpener.statelessResetTokenParameter(handshake)?.let { issuedTokens += it }
        val (resets, unopenable) = unopened.partition { it.isStatelessReset() }
        failures += unopenable.map { it.failure() }
        return Report(
            clientHelloRandom = QuicPacketOpener.helloRandom(clientHello).toHexString(),
            suite = suite,
            opened = opened.toMap(),
            failures = failures.toList(),
            statelessResets = resets.size,
            clientPlaintextHasPayload = clientHasPayload,
            serverPlaintextHasPayload = serverHasPayload,
        )
    }

    /** Opens every packet in [datagrams]; true when a 1-RTT plaintext carried [payload]. */
    private fun openAll(
        sender: String,
        datagrams: List<ByteArray>,
        shortDcidLength: Int,
        keys: Map<String, QuicPacketOpener.PacketKeys>,
    ): Boolean {
        var sawPayload = false
        datagrams.forEachIndexed { index, datagram ->
            for (packet in QuicPacketOpener.locate(datagram, shortDcidLength)) {
                val space =
                    when (packet) {
                        is QuicPacketOpener.Located.Short -> "1-RTT"
                        is QuicPacketOpener.Located.Long ->
                            when (packet.type) {
                                QuicPacketOpener.LongType.Initial -> "Initial"
                                QuicPacketOpener.LongType.Handshake -> "Handshake"
                                QuicPacketOpener.LongType.Retry -> continue
                                QuicPacketOpener.LongType.ZeroRtt -> "0-RTT"
                            }
                    }
                val key = "$sender $space"
                val spaceKeys = keys[space] ?: throw AssertionError("$key packet in datagram $index, but no 0-RTT was offered")
                try {
                    val opened = QuicPacketOpener.open(datagram, packet, spaceKeys, largest[key] ?: -1)
                    largest[key] = maxOf(largest[key] ?: -1, opened.packetNumber)
                    this.opened[key] = (this.opened[key] ?: 0) + 1
                    if (space == "1-RTT" && opened.payload.containsSubsequence(payload)) sawPayload = true
                    when (key) {
                        "server Handshake" -> serverHandshakeCrypto += QuicPacketOpener.cryptoChunks(opened.payload)
                        "server 1-RTT" -> issuedTokens += QuicPacketOpener.newConnectionIdTokens(opened.payload)
                    }
                } catch (e: PacketNotOpened) {
                    unopened += Unopened(key, index, datagram, packet)
                }
            }
        }
        return sawPayload
    }

    /** A whole short-header datagram from the server, ending in a token the server issued (RFC 9000 §10.3.1). */
    private fun Unopened.isStatelessReset(): Boolean {
        if (key != "server 1-RTT" || packet.start != 0 || datagram.size < MIN_RESET) return false
        val trailing = datagram.copyOfRange(datagram.size - QuicPacketOpener.RESET_TOKEN_LENGTH, datagram.size)
        return issuedTokens.any { it.contentEquals(trailing) }
    }

    private fun Unopened.failure(): String =
        "$key packet in datagram $index (${datagram.size} B) failed authentication: ${datagram.toHexString().take(SHOWN_HEX)}…"

    private fun ByteArray.containsSubsequence(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

    private companion object {
        /** RFC 9000 §10.3: the least a stateless reset is, a first byte and four unpredictable ones before the token. */
        const val MIN_RESET = 21

        /** How much of a datagram a failure shows. */
        const val SHOWN_HEX = 96
    }
}
