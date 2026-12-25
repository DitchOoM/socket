// Third-party notice: THIRD_PARTY_NOTICES/h3spec.md
package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.quic.quiche.core.inject.ClientHello
import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.quic.quiche.core.inject.QuicWire
import com.ditchoom.quic.quiche.core.inject.TlsExtensions
import com.ditchoom.sansio.testkit.conformance.CaseId

/** The end of the connection a row holds to the RFC: the one that reads the forged packet. */
internal enum class Peer {
    Server,
    Client,
    ;

    /** The end under test. */
    val own: PacketInjector.Endpoint
        get() = forger.other

    /** The other end, whose packets the injector rewrites. */
    val forger: PacketInjector.Endpoint
        get() =
            when (this) {
                Server -> PacketInjector.Endpoint.Client
                Client -> PacketInjector.Endpoint.Server
            }
}

/** What the connection has been through when the forged packet reaches it (RFC 9000 §9). */
internal enum class ConnState {
    /** Handshake done and confirmed, spare connection ids issued, nothing else. */
    Fresh,

    /** The client probed a second path, validated it and moved to it. */
    AfterMove,

    /** The client probed a second path and the answer to its challenge is still on the way: the probe is being validated. */
    WhileValidating,

    /** The client moved to a second path and back to the first. */
    AfterMoveBack,

    /** The peer under test sent a CONNECTION_CLOSE of its own already and is closing. */
    Closing,
}

/** What a forged packet's frames may count on: the ends the injector has to continue from. */
internal class ForgeContext(
    val peer: Peer,
    /** Where the forger's crypto stream at the packet's level ends: the offset a CRYPTO frame must have to be the next one read. */
    val cryptoEnd: Long,
)

/** What one row forges. */
internal sealed interface PortedForge {
    /** A packet of the forger's at [level], its payload or header bits as [edit] says. */
    class InPacket(
        val level: PacketInjector.Level,
        val edit: (ForgeContext) -> PacketInjector.Edit,
    ) : PortedForge

    /**
     * The extensions of the hello that opens the handshake: the client's ClientHello as [toServer] edits them, and the server's
     * EncryptedExtensions as [toClient] edits them (RFC 9001 §8: each end checks what the other's hello carries).
     */
    class Hello(
        val toServer: (TlsExtensions) -> TlsExtensions,
        val toClient: (TlsExtensions) -> TlsExtensions,
    ) : PortedForge
}

/** Why a row does not run against a client. */
internal sealed interface ClientExemption {
    /** The frame is one a server may send a client (RFC 9000 §12.4, §19), so a client has nothing to refuse. */
    class LegalFromAServer(
        val rfc: String,
    ) : ClientExemption

    /** The rule binds a server only: what is forged is the client's hello, which a client never reads (RFC 9001 §8). */
    class ServerOnlyRule(
        val rfc: String,
    ) : ClientExemption
}

/** The duty a row puts on a client that reads the forged packet. */
internal sealed interface ClientDuty {
    /** The same rule binds a client: the same verdict. */
    data object Same : ClientDuty

    /** None, for [reason]. */
    class Exempt(
        val reason: ClientExemption,
    ) : ClientDuty

    /** The rule binds a client, which does [observed] instead of what the row requires: a deviation of the client, pinned as the server's are. */
    class Deviates(
        val observed: Observed,
        val rfc: String,
    ) : ClientDuty
}

/**
 * One of the 29 h3spec cases that no HTTP/3 code of ours answers and that the first 15 rows ([H3SPEC_TRANSPORT_ROWS]) leave:
 * [id] is h3spec's own text; [required] is what [rfc] makes of it. [pinned] is what the stack does, [required] where it
 * conforms, and a deviation otherwise (see [H3SpecTransportRow]); [alsoLegal] are other verdicts the RFC allows.
 */
internal class PortedRow(
    val id: CaseId.H3Spec,
    val rfc: String,
    val forge: PortedForge,
    val required: Observed,
    val pinned: Observed = required,
    val alsoLegal: List<Observed> = emptyList(),
    val client: ClientDuty = ClientDuty.Same,
) {
    init {
        require(client !is ClientDuty.Deviates || client.observed != required) { "${id.source}: the client does what the RFC requires" }
    }

    val conforms: Boolean get() = pinned == required || pinned in alsoLegal

    /** What the row holds [peer] to, before any state: its required verdict, or the deviation it is pinned to. */
    fun pinnedFor(peer: Peer): Observed =
        when {
            peer == Peer.Server -> pinned
            client is ClientDuty.Deviates -> client.observed
            else -> pinned
        }

    /** Where the connection can be put before the row's packet comes: a 1-RTT packet in any state; the rest only mid-handshake. */
    val states: List<ConnState>
        get() =
            if (forge is PortedForge.InPacket && forge.level == PacketInjector.Level.OneRtt) ConnState.entries else listOf(ConnState.Fresh)

    /**
     * The row's forge made useless: a packet the peer cannot open, or a hello left as it was. A row must be red under it, or it
     * passes for a reason other than its forged packet.
     */
    fun broken(): PortedForge =
        when (forge) {
            is PortedForge.InPacket ->
                PortedForge.InPacket(forge.level) { c ->
                    val edit = forge.edit(c)
                    PacketInjector.Edit(edit.reservedBits, edit.payload, corrupt = true)
                }
            is PortedForge.Hello -> PortedForge.Hello({ it }, { it })
        }

    /** The peers the row binds. */
    val peers: List<Peer>
        get() = if (client is ClientDuty.Exempt) listOf(Peer.Server) else Peer.entries
}

private fun case(fragment: String): CaseId.H3Spec = H3SPEC_CASES.single { fragment in it.source }

/** The close code the Closing state's peer sent before the forged packet came. */
internal const val CLOSING_APPLICATION_CODE = 0x77L

/** Stream ids by who made them (RFC 9000 §2.1: the low two bits say who, and whether it carries data one way or both). */
private object Ids {
    /** A bidirectional stream the forger opens. */
    fun theirBidi(peer: Peer) = if (peer == Peer.Server) 0L else 1L

    /** A bidirectional stream the peer under test would open, and has not. */
    fun ownBidiNotMade(peer: Peer) = if (peer == Peer.Server) 1L else 0L

    /** A unidirectional stream the peer under test would open (send-only for it), and has not. */
    fun ownUni(peer: Peer) = if (peer == Peer.Server) 3L else 2L

    /** A unidirectional stream the forger opens: the peer under test only receives on it. */
    fun theirUni(peer: Peer) = if (peer == Peer.Server) 2L else 3L

    /** A bidirectional stream of the forger's far past any limit the stack grants. */
    fun theirBidiBeyondTheLimit(peer: Peer) = (1L shl 40) * 4 + theirBidi(peer)
}

/** Padding first, as every forged packet of the table starts, so that header protection has its sample, then [frames]. */
private fun inOneRtt(frames: (ForgeContext) -> ByteArray) =
    PortedForge.InPacket(PacketInjector.Level.OneRtt) { c -> PacketInjector.Edit(payload = { QuicWire.padding(32) + frames(c) }) }

private fun inHandshake(frames: (ForgeContext) -> ByteArray) =
    PortedForge.InPacket(PacketInjector.Level.Handshake) { c -> PacketInjector.Edit(payload = { QuicWire.padding(32) + frames(c) }) }

private fun violation(code: Long) = Observed.WireClose(code)

/** A TLS handshake message of [type]: KeyUpdate's one byte says nothing is requested of the peer, EndOfEarlyData's body is empty. */
private fun tlsMessage(type: Int): ByteArray =
    QuicWire.tlsMessage(
        type,
        when (type) {
            QuicWire.TlsMessage.KEY_UPDATE -> byteArrayOf(0)
            else -> ByteArray(0)
        },
    )

/**
 * A TLS message of [type] in the place of the first handshake message the forger's flight carries (the client's Finished, the
 * server's EncryptedExtensions): the message the peer expects there never comes (RFC 8446 §4.4.4).
 */
private fun tlsMessageInPlaceOfTheFlight(type: Int) = inHandshake { QuicWire.crypto(0, tlsMessage(type)) }

/** [type], or the number the drafts before RFC 9001 gave the transport parameters extension when it is that one. */
private fun draftCodepoint(type: Int) =
    if (type == ClientHello.ExtensionType.QUIC_TRANSPORT_PARAMETERS) ClientHello.ExtensionType.QUIC_TRANSPORT_PARAMETERS_DRAFT else type

/** An application protocol no server of ours speaks. */
private const val UNSUPPORTED_ALPN = "h3spec-none"

/** The 29 rows. */
internal val H3SPEC_PORTED_ROWS: List<PortedRow> =
    listOf(
        PortedRow(
            case("a STREAM frame with a large offset"),
            "RFC 9000 §4.1, §19.8",
            inOneRtt { c -> QuicWire.stream(Ids.theirBidi(c.peer), offset = 1L shl 40, data = byteArrayOf(1)) },
            violation(TransportCode.FLOW_CONTROL_ERROR),
        ),
        PortedRow(
            case("a stream ID exceeds the limit"),
            "RFC 9000 §4.6, §19.8",
            inOneRtt { c -> QuicWire.stream(Ids.theirBidiBeyondTheLimit(c.peer), offset = 0, data = byteArrayOf(1)) },
            violation(TransportCode.STREAM_LIMIT_ERROR),
        ),
        PortedRow(
            case("an ACK range reaches below zero"),
            "RFC 9000 §19.3.1",
            inOneRtt { QuicWire.ackWithFirstRange(largest = 0, firstRange = 1) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
        ),
        PortedRow(
            case("a frame of unknown type is received"),
            "RFC 9000 §12.4",
            inOneRtt { QuicWire.unknownFrame(0x1f) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
        ),
        PortedRow(
            case("on no frames"),
            "RFC 9000 §12.4",
            PortedForge.InPacket(PacketInjector.Level.OneRtt) { PacketInjector.Edit(payload = { ByteArray(0) }) },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
        PortedRow(
            case("CRYPTO data is buffered beyond the limit"),
            "RFC 9000 §7.5",
            inOneRtt { QuicWire.crypto(offset = 1L shl 20, data = ByteArray(16)) },
            violation(TransportCode.CRYPTO_BUFFER_EXCEEDED),
        ),
        PortedRow(
            case("PATH_CHALLENGE in Handshake"),
            "RFC 9000 §12.4",
            inHandshake { QuicWire.pathChallenge() },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
        PortedRow(
            case("RETIRE_CONNECTION_ID for a sequence number never issued"),
            "RFC 9000 §19.16",
            inOneRtt { QuicWire.retireConnectionId(sequence = 1000) },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
        PortedRow(
            case("STREAM_DATA_BLOCKED in Handshake"),
            "RFC 9000 §12.4",
            inHandshake { c -> QuicWire.streamDataBlocked(Ids.theirBidi(c.peer), limit = 0) },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
        PortedRow(
            case("if DATA_BLOCKED in Handshake"),
            "RFC 9000 §12.4",
            inHandshake { QuicWire.dataBlocked(limit = 0) },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
        PortedRow(
            case("RESET_STREAM is received for a send-only stream"),
            "RFC 9000 §19.4",
            inOneRtt { c -> QuicWire.resetStream(Ids.ownUni(c.peer)) },
            violation(TransportCode.STREAM_STATE_ERROR),
        ),
        PortedRow(
            case("STOP_SENDING is received for a non-existing stream"),
            "RFC 9000 §19.5",
            inOneRtt { c -> QuicWire.stopSending(Ids.ownBidiNotMade(c.peer)) },
            violation(TransportCode.STREAM_STATE_ERROR),
        ),
        PortedRow(
            case("if NEW_TOKEN is received"),
            "RFC 9000 §19.7",
            inOneRtt { QuicWire.newToken(ByteArray(16) { 0x44 }) },
            violation(TransportCode.PROTOCOL_VIOLATION),
            client = ClientDuty.Exempt(ClientExemption.LegalFromAServer("RFC 9000 §19.7")),
        ),
        PortedRow(
            case("a STREAM frame for a locally-initiated stream"),
            "RFC 9000 §19.8",
            inOneRtt { c -> QuicWire.stream(Ids.ownBidiNotMade(c.peer), offset = 0, data = byteArrayOf(1)) },
            violation(TransportCode.STREAM_STATE_ERROR),
        ),
        PortedRow(
            case("a STREAM frame for a send-only stream"),
            "RFC 9000 §19.8",
            inOneRtt { c -> QuicWire.stream(Ids.ownUni(c.peer), offset = 0, data = byteArrayOf(1)) },
            violation(TransportCode.STREAM_STATE_ERROR),
        ),
        PortedRow(
            case("MAX_STREAM_DATA is received for a stream that has not yet been created"),
            "RFC 9000 §19.10",
            inOneRtt { c -> QuicWire.maxStreamData(Ids.ownBidiNotMade(c.peer), maximum = 1000) },
            violation(TransportCode.STREAM_STATE_ERROR),
        ),
        PortedRow(
            case("MAX_STREAM_DATA is received for a receive-only stream"),
            "RFC 9000 §19.10",
            inOneRtt { c -> QuicWire.maxStreamData(Ids.theirUni(c.peer), maximum = 1000) },
            violation(TransportCode.STREAM_STATE_ERROR),
        ),
        PortedRow(
            case("invalid MAX_STREAMS"),
            "RFC 9000 §19.11",
            inOneRtt { QuicWire.maxStreams((1L shl 60) + 1, bidirectional = true) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
        ),
        PortedRow(
            case("invalid STREAMS_BLOCKED"),
            "RFC 9000 §19.14",
            inOneRtt { QuicWire.streamsBlocked((1L shl 60) + 1, bidirectional = true) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
            alsoLegal = listOf(violation(TransportCode.STREAM_LIMIT_ERROR)),
        ),
        PortedRow(
            case("invalid Retire_Prior_To"),
            "RFC 9000 §19.15",
            inOneRtt { QuicWire.newConnectionId(sequence = 1, retirePriorTo = 2, connectionId = ByteArray(8) { 0x55 }) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
        ),
        PortedRow(
            case("0-byte CID"),
            "RFC 9000 §19.15",
            inOneRtt { QuicWire.newConnectionId(sequence = 1, retirePriorTo = 0, connectionId = ByteArray(0)) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
        ),
        PortedRow(
            case("if HANDSHAKE_DONE is received"),
            "RFC 9000 §19.20",
            inOneRtt { QuicWire.handshakeDone() },
            violation(TransportCode.PROTOCOL_VIOLATION),
            client = ClientDuty.Exempt(ClientExemption.LegalFromAServer("RFC 9000 §19.20")),
        ),
        PortedRow(
            case("KeyUpdate in Handshake"),
            "RFC 9001 §6",
            tlsMessageInPlaceOfTheFlight(QuicWire.TlsMessage.KEY_UPDATE),
            violation(TransportCode.cryptoError(TransportCode.Alert.UNEXPECTED_MESSAGE)),
        ),
        PortedRow(
            case("KeyUpdate in 1-RTT"),
            "RFC 9001 §6",
            inOneRtt { c -> QuicWire.crypto(c.cryptoEnd, tlsMessage(QuicWire.TlsMessage.KEY_UPDATE)) },
            violation(TransportCode.cryptoError(TransportCode.Alert.UNEXPECTED_MESSAGE)),
        ),
        PortedRow(
            case("no application protocols are supported"),
            "RFC 9001 §8.1",
            PortedForge.Hello(
                toServer = { all ->
                    all.map { (type, data) ->
                        type to
                            if (type == ClientHello.ExtensionType.ALPN) ClientHello.alpnOf(UNSUPPORTED_ALPN) else data
                    }
                },
                toClient = { all -> all.filter { it.first != ClientHello.ExtensionType.ALPN } },
            ),
            violation(TransportCode.cryptoError(TransportCode.Alert.NO_APPLICATION_PROTOCOL)),
        ),
        PortedRow(
            case("the quic_transport_parameters extension is not included"),
            "RFC 9001 §8.2",
            PortedForge.Hello(
                toServer = { all -> all.filter { it.first != ClientHello.ExtensionType.QUIC_TRANSPORT_PARAMETERS } },
                toClient = { all -> all.filter { it.first != ClientHello.ExtensionType.QUIC_TRANSPORT_PARAMETERS } },
            ),
            violation(TransportCode.cryptoError(TransportCode.Alert.MISSING_EXTENSION)),
        ),
        PortedRow(
            case("only the draft quic_transport_parameters"),
            "RFC 9001 §8.2",
            PortedForge.Hello(
                toServer = { all -> all.map { (type, data) -> draftCodepoint(type) to data } },
                toClient = { all -> all.map { (type, data) -> draftCodepoint(type) to data } },
            ),
            violation(TransportCode.cryptoError(TransportCode.Alert.MISSING_EXTENSION)),
            // Our client reads an EncryptedExtensions with the draft's extension only: it answers the extension nobody offered
            // (RFC 8446 §4.2, unsupported_extension) before it misses the one RFC 9001 §8.2 requires (missing_extension).
            client = ClientDuty.Deviates(violation(TransportCode.cryptoError(TransportCode.Alert.UNSUPPORTED_EXTENSION)), "RFC 9001 §8.2"),
        ),
        PortedRow(
            case("EndOfEarlyData"),
            "RFC 9001 §8.3",
            tlsMessageInPlaceOfTheFlight(QuicWire.TlsMessage.END_OF_EARLY_DATA),
            violation(TransportCode.cryptoError(TransportCode.Alert.UNEXPECTED_MESSAGE)),
        ),
        PortedRow(
            case("CRYPTO in 0-RTT"),
            "RFC 9001 §8.3",
            PortedForge.InPacket(PacketInjector.Level.ZeroRtt) {
                PacketInjector.Edit(payload = { QuicWire.padding(32) + QuicWire.crypto(offset = 0, data = ByteArray(8)) })
            },
            violation(TransportCode.PROTOCOL_VIOLATION),
            client = ClientDuty.Exempt(ClientExemption.ServerOnlyRule("RFC 9001 §4.1: only a client sends 0-RTT, a server reads it")),
        ),
    )

/**
 * The rows of the first 15 ([H3SPEC_TRANSPORT_ROWS]) whose packet is a 1-RTT one, as [PortedRow]s: they too are held to the same
 * verdict in every state and against both ends. They stand for ledger entries of the first table, not of this one.
 */
internal val H3SPEC_TRANSPORT_ONE_RTT_ROWS: List<PortedRow> =
    listOf(
        PortedRow(
            case("a frame is cut short"),
            "RFC 9000 §12.4, §19.8",
            // A STREAM frame promising 100 bytes of data in a packet that holds 3 of them.
            inOneRtt { c -> QuicWire.streamCutShort(Ids.theirBidi(c.peer), promised = 100, carried = 3) },
            violation(TransportCode.FRAME_ENCODING_ERROR),
        ),
        PortedRow(
            case("an ACK for a packet never sent"),
            "RFC 9000 §13.1",
            inOneRtt { QuicWire.ack(UNSENT_PACKET_NUMBER) },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
        PortedRow(
            case("reserved bits in Short are non-zero"),
            "RFC 9000 §17.3.1",
            PortedForge.InPacket(PacketInjector.Level.OneRtt) { PacketInjector.Edit(reservedBits = 3) },
            violation(TransportCode.PROTOCOL_VIOLATION),
        ),
    )

/** Every row played in every state: the 1-RTT rows of both tables. */
internal val H3SPEC_STATE_ROWS: List<PortedRow> =
    (H3SPEC_PORTED_ROWS + H3SPEC_TRANSPORT_ONE_RTT_ROWS).filter { it.states.size > 1 }

/** What a row is held to in [state]: its own verdict, and in the Closing state the close the peer had already sent (RFC 9000 §10.2). */
internal fun PortedRow.expectedIn(
    state: ConnState,
    peer: Peer,
): Observed =
    when (state) {
        ConnState.Closing -> Observed.KeepsItsClose(CLOSING_APPLICATION_CODE)
        else -> pinnedFor(peer)
    }
