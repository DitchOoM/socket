// Third-party notice: THIRD_PARTY_NOTICES/h3spec.md
package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.QuichePairByHand.Datagram
import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.quic.quiche.core.inject.QuicWire
import com.ditchoom.quic.quiche.core.inject.QuicWire.ParameterId
import com.ditchoom.quic.quiche.core.inject.TransportParameters
import com.ditchoom.quic.quiche.core.testing.filesByName
import com.ditchoom.quic.quiche.core.testing.platformMigrationSimEnv
import com.ditchoom.quic.quiche.core.testing.removeScratchDirectory
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.WorkMeter

/** The RFC 9000 §20.1 transport error codes the rows name. */
internal object TransportCode {
    const val FLOW_CONTROL_ERROR = 0x3L
    const val STREAM_LIMIT_ERROR = 0x4L
    const val STREAM_STATE_ERROR = 0x5L
    const val FRAME_ENCODING_ERROR = 0x7L
    const val TRANSPORT_PARAMETER_ERROR = 0x8L
    const val PROTOCOL_VIOLATION = 0xAL
    const val CRYPTO_BUFFER_EXCEEDED = 0xDL

    /** RFC 9001 §4.8: a TLS alert [alert] ends the connection with the error code 0x100 + the alert. */
    fun cryptoError(alert: Int): Long = 0x100L + alert

    /** The TLS alert numbers (RFC 8446 §6) the TLS rows name. */
    object Alert {
        const val UNEXPECTED_MESSAGE = 10
        const val MISSING_EXTENSION = 109
        const val UNSUPPORTED_EXTENSION = 110
        const val NO_APPLICATION_PROTOCOL = 120
    }

    fun name(code: Long): String =
        when (code) {
            FLOW_CONTROL_ERROR -> "FLOW_CONTROL_ERROR"
            STREAM_LIMIT_ERROR -> "STREAM_LIMIT_ERROR"
            STREAM_STATE_ERROR -> "STREAM_STATE_ERROR"
            FRAME_ENCODING_ERROR -> "FRAME_ENCODING_ERROR"
            TRANSPORT_PARAMETER_ERROR -> "TRANSPORT_PARAMETER_ERROR"
            PROTOCOL_VIOLATION -> "PROTOCOL_VIOLATION"
            CRYPTO_BUFFER_EXCEEDED -> "CRYPTO_BUFFER_EXCEEDED"
            cryptoError(Alert.UNEXPECTED_MESSAGE) -> "CRYPTO_ERROR(unexpected_message)"
            cryptoError(Alert.MISSING_EXTENSION) -> "CRYPTO_ERROR(missing_extension)"
            cryptoError(Alert.UNSUPPORTED_EXTENSION) -> "CRYPTO_ERROR(unsupported_extension)"
            cryptoError(Alert.NO_APPLICATION_PROTOCOL) -> "CRYPTO_ERROR(no_application_protocol)"
            else -> "0x${code.toString(16)}"
        }
}

/**
 * What a peer under test did with a packet the injector forged: the outcomes a conformance row can pin. [code] is the RFC
 * 9000 §20.1 transport error code, as quiche's `local_error` or the peer's CONNECTION_CLOSE says it. A row's verdict is
 * one of these, so a wrong code, a close that is never sent and a close that is sent are different, readable failures.
 */
internal sealed interface Observed {
    /** quiche closed the connection and wrote no CONNECTION_CLOSE: the peer is never told. */
    data class SilentClose(
        val code: Long,
    ) : Observed {
        override fun toString() = "closes with ${TransportCode.name(code)} and sends no CONNECTION_CLOSE"
    }

    /** The peer sent a transport CONNECTION_CLOSE with [code]. */
    data class WireClose(
        val code: Long,
    ) : Observed {
        override fun toString() = "sends CONNECTION_CLOSE ${TransportCode.name(code)}"
    }

    /**
     * The connection was closing already, with [code], when the forged packet reached it, and it is closing with that code
     * still: the packet changed nothing (RFC 9000 §10.2).
     */
    data class KeepsItsClose(
        val code: Long,
    ) : Observed {
        override fun toString() = "keeps its own close ${TransportCode.name(code)}"
    }

    /** The connection stands and the peer answered: it read the forged packet, as well as any, and did not close. */
    data object Answered : Observed {
        override fun toString() = "accepts the packet and answers"
    }

    /** The connection stands and the peer sent nothing: the forged packet was dropped unread. */
    data object Dropped : Observed {
        override fun toString() = "drops the packet unread"
    }
}

/** What an injector changes in the real client's traffic. */
internal sealed interface Tamper {
    /** The client's ClientHello, its transport parameters edited (RFC 9000 §7.4, §18.2). */
    class Parameters(
        val edit: (TransportParameters) -> TransportParameters,
    ) : Tamper

    /** The client's first Initial, with [frames] after its CRYPTO frame (RFC 9000 §13.1: an ACK nobody could have earned). */
    class FirstInitial(
        val frames: ByteArray,
    ) : Tamper

    /**
     * One packet of the client's, at [level], with [edit] (RFC 9000 §12.4, §17.2, §17.3.1). [arrival] says whether the
     * server has sent its own 1-RTT packets by the time a 1-RTT [level] packet reaches it.
     */
    class Packet(
        val level: PacketInjector.Level,
        val edit: PacketInjector.Edit,
        val arrival: Arrival = Arrival.AfterServerFlight,
    ) : Tamper {
        /** When the forged 1-RTT packet reaches the server. */
        enum class Arrival {
            /** The client's Finished arrived and the server answered with its first 1-RTT packets; the forged one follows. */
            AfterServerFlight,

            /** The forged 1-RTT packet is in the datagram of the client's Finished: the server has sent nothing in 1-RTT yet. */
            WithClientFinished,
        }
    }

    /**
     * The same tamper that cannot work: parameters left as they were (a ClientHello that is fine), or the packet corrupted so
     * that the peer cannot open it. A row must be red under it, or it passes for a reason other than its forged packet.
     */
    fun broken(): Tamper =
        when (this) {
            is Parameters -> Parameters { it }
            is FirstInitial -> FirstInitial(ByteArray(0))
            is Packet -> Packet(level, PacketInjector.Edit(edit.reservedBits, edit.payload, corrupt = true), arrival)
        }
}

/**
 * One of the 15 h3spec cases that probe QUIC transport behaviour (RFC 9000), which no HTTP/3 code of ours answers: [id]
 * is h3spec's own text, verbatim (the leaf under its "QUIC servers" group, as `cases.txt` lists it). [required] is what
 * [rfc] makes of the case. The row holds the stack to [pinned], which is [required] where the stack conforms (quiche as
 * patched in `quic-quiche/patches/`) and what quiche does otherwise: that is a deviation, and the ledger says why the
 * stack keeps it. A deviating row whose behaviour starts to equal [required] fails as stale: the case now passes externally
 * and leaves expected-failures.txt.
 */
internal class H3SpecTransportRow(
    description: String,
    val rfc: String,
    val tamper: Tamper,
    val required: Observed,
    val pinned: Observed = required,
) {
    val id = CaseId.H3Spec(description)

    /** True when the stack does what [rfc] requires; false when [pinned] is a deviation. */
    val conforms: Boolean get() = pinned == required
}

private fun transportParameterRow(
    description: String,
    rfc: String,
    edit: (TransportParameters) -> TransportParameters,
) = H3SpecTransportRow(
    description,
    rfc,
    Tamper.Parameters(edit),
    required = Observed.WireClose(TransportCode.TRANSPORT_PARAMETER_ERROR),
)

/** One more stream than RFC 9000 §18.2 allows a peer to open: 2^60 + 1. */
private const val TOO_MANY_STREAMS = (1L shl 60) + 1

/** A packet number nobody has sent down a connection this short: h3spec's own (TransportError.hs, `ackForUnsentPacket`). */
internal const val UNSENT_PACKET_NUMBER = 1_000_000L

/** The 15 rows. */
internal val H3SPEC_TRANSPORT_ROWS: List<H3SpecTransportRow> =
    listOf(
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if initial_source_connection_id is missing [Transport 7.3]",
            "RFC 9000 §7.3, §18.2",
        ) {
            it.without(ParameterId.INITIAL_SOURCE_CONNECTION_ID)
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if original_destination_connection_id is received [Transport 18.2]",
            "RFC 9000 §18.2",
        ) {
            it.with(ParameterId.ORIGINAL_DESTINATION_CONNECTION_ID, ByteArray(8) { 0x0d })
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if preferred_address is received [Transport 18.2]",
            "RFC 9000 §18.2",
        ) {
            // IPv4 address and port, IPv6 address and port, a connection id of 8 bytes behind its length, and a 16-byte reset token (§18.2).
            it.with(ParameterId.PREFERRED_ADDRESS, ByteArray(4 + 2 + 16 + 2) + byteArrayOf(8) + ByteArray(8) { 0x0e } + ByteArray(16))
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if retry_source_connection_id is received [Transport 18.2]",
            "RFC 9000 §18.2",
        ) {
            it.with(ParameterId.RETRY_SOURCE_CONNECTION_ID, ByteArray(8) { 0x0f })
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if stateless_reset_token is received [Transport 18.2]",
            "RFC 9000 §18.2",
        ) {
            it.with(ParameterId.STATELESS_RESET_TOKEN, ByteArray(16) { 0x11 })
        },
        H3SpecTransportRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if a parameter value is malformed [Transport 18]",
            "RFC 9000 §18",
            Tamper.Parameters {
                // max_idle_timeout is one variable-length integer; this value is the first two bytes of a four-byte one.
                it.with(ParameterId.MAX_IDLE_TIMEOUT, byteArrayOf(0x80.toByte(), 0x00))
            },
            required = Observed.WireClose(TransportCode.TRANSPORT_PARAMETER_ERROR),
        ),
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if max_udp_payload_size < 1200 [Transport 7.4 and 18.2]",
            "RFC 9000 §7.4, §18.2",
        ) {
            it.withInteger(ParameterId.MAX_UDP_PAYLOAD_SIZE, 1199)
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if ack_delay_exponent > 20 [Transport 7.4 and 18.2]",
            "RFC 9000 §7.4, §18.2",
        ) {
            it.withInteger(ParameterId.ACK_DELAY_EXPONENT, 21)
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if max_ack_delay >= 2^14 [Transport 7.4 and 18.2]",
            "RFC 9000 §7.4, §18.2",
        ) {
            it.withInteger(ParameterId.MAX_ACK_DELAY, 1L shl 14)
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if initial_max_streams_bidi > 2^60 [Transport 18.2]",
            "RFC 9000 §18.2",
        ) {
            it.withInteger(ParameterId.INITIAL_MAX_STREAMS_BIDI, TOO_MANY_STREAMS)
        },
        transportParameterRow(
            "MUST send TRANSPORT_PARAMETER_ERROR if initial_max_streams_uni > 2^60 [Transport 18.2]",
            "RFC 9000 §18.2",
        ) {
            it.withInteger(ParameterId.INITIAL_MAX_STREAMS_UNI, TOO_MANY_STREAMS)
        },
        H3SpecTransportRow(
            "MUST send FRAME_ENCODING_ERROR if a frame is cut short [Transport 12.4]",
            "RFC 9000 §12.4, §19.8",
            Tamper.Packet(
                PacketInjector.Level.OneRtt,
                // A STREAM frame promising 100 bytes of data in a packet that holds 3 of them.
                PacketInjector.Edit(payload = { QuicWire.padding(32) + QuicWire.streamCutShort(0, promised = 100, carried = 3) }),
            ),
            required = Observed.WireClose(TransportCode.FRAME_ENCODING_ERROR),
        ),
        H3SpecTransportRow(
            "SHOULD send PROTOCOL_VIOLATION on an ACK for a packet never sent [Transport 13.1]",
            "RFC 9000 §13.1",
            // h3spec forges the ACK into every 1-RTT packet its client builds, the first of them in the datagram of its Finished.
            Tamper.Packet(
                PacketInjector.Level.OneRtt,
                PacketInjector.Edit(payload = { QuicWire.padding(32) + QuicWire.ack(UNSENT_PACKET_NUMBER) }),
                Tamper.Packet.Arrival.WithClientFinished,
            ),
            required = Observed.WireClose(TransportCode.PROTOCOL_VIOLATION),
        ),
        H3SpecTransportRow(
            "MUST send PROTOCOL_VIOLATION if reserved bits in Handshake are non-zero [Transport 17.2]",
            "RFC 9000 §17.2",
            Tamper.Packet(PacketInjector.Level.Handshake, PacketInjector.Edit(reservedBits = 3)),
            required = Observed.WireClose(TransportCode.PROTOCOL_VIOLATION),
        ),
        H3SpecTransportRow(
            "MUST send PROTOCOL_VIOLATION if reserved bits in Short are non-zero [Transport 17.3.1]",
            "RFC 9000 §17.3.1",
            Tamper.Packet(PacketInjector.Level.OneRtt, PacketInjector.Edit(reservedBits = 3)),
            required = Observed.WireClose(TransportCode.PROTOCOL_VIOLATION),
        ),
    )

/**
 * Runs one row: a real quiche client and server on one virtual clock, the client's traffic rewritten by the injector at the
 * level the row names, and what the server did with it read from quiche's own `local_error` and from what the server sent.
 */
internal object H3SpecTransportRowRunner {
    suspend fun observe(tamper: Tamper): Observed {
        val env = platformMigrationSimEnv()
        val api = env.api
        val dir = scratchDirectory("h3spec-transport-row")
        val keyLogName = "client.keys"
        val pair = QuichePairByHand.open(env, configureClient = { api.configLogKeys(it) })
        try {
            check(api.connSetKeylogPath(pair.client, "$dir/$keyLogName")) { "keylog path refused" }
            val hello = pair.sends(pair.client)
            val injector =
                PacketInjector(hello.map { it.bytes }, QUIC_ISSUED_CONN_ID_LEN) { filesByName(dir)[keyLogName].orEmpty() }
            val toServer: List<Datagram> =
                when (tamper) {
                    is Tamper.Parameters -> {
                        val rewritten = injector.rewriteTransportParameters(tamper.edit)
                        rewritten.map { Datagram(it, hello.first().clientEndpoint) }
                    }
                    is Tamper.FirstInitial ->
                        injector.rewriteClientHello(tamper.frames).map { Datagram(it, hello.first().clientEndpoint) }
                    is Tamper.Packet -> {
                        completeHandshake(pair, hello)
                        val flight =
                            when (tamper.level) {
                                PacketInjector.Level.ZeroRtt -> error("a 0-RTT packet is forged by the ported-row runner")
                                PacketInjector.Level.Handshake -> pair.sends(pair.client)
                                PacketInjector.Level.OneRtt -> {
                                    when (tamper.arrival) {
                                        Tamper.Packet.Arrival.AfterServerFlight -> {
                                            // The client's Finished reaches the server whole, then the client writes on a stream.
                                            pair.deliver(pair.sends(pair.client), pair.server)
                                            pair.elapse(DEFAULT_PATH_LATENCY)
                                            pair.deliver(pair.sends(pair.server), pair.client)
                                            check(
                                                pair.established(pair.server),
                                            ) { "the server did not complete the handshake: ${pair.closed(pair.server)}" }
                                            check(pair.streamSend(pair.client, QuicStreamId(0), "ping", fin = false) == 4)
                                            pair.sends(pair.client)
                                        }
                                        // The stream data rides the Finished's datagram: the server reads it before it has sent a 1-RTT packet.
                                        Tamper.Packet.Arrival.WithClientFinished -> {
                                            check(pair.streamSend(pair.client, QuicStreamId(0), "ping", fin = false) == 4)
                                            pair.sends(pair.client)
                                        }
                                    }
                                }
                            }
                        val type = if (tamper.level == PacketInjector.Level.Handshake) "Handshake" else "1-RTT"
                        flight.map { d ->
                            if (type in
                                d.packetTypes
                            ) {
                                Datagram(injector.reseal(d.bytes, tamper.level, tamper.edit), d.clientEndpoint)
                            } else {
                                d
                            }
                        }
                    }
                }
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(toServer, pair.server)
            val replies = pair.sends(pair.server).map { it.bytes }
            // The engine is a real quiche pair on virtual time, not a harness: what it did is the datagrams that crossed.
            WorkMeter.charge((hello.size + toServer.size + replies.size).toLong())
            val wire = injector.closesIn(replies).filterNot { it.frame.application }
            val local = api.connLocalError(pair.server)
            return when {
                wire.isNotEmpty() -> Observed.WireClose(wire.first().frame.code)
                local != null || api.connIsClosed(pair.server) ->
                    Observed.SilentClose((local ?: error("closed with no local error: ${pair.closed(pair.server)}")).code)
                replies.isNotEmpty() -> Observed.Answered
                else -> Observed.Dropped
            }
        } finally {
            pair.close()
            removeScratchDirectory(dir)
        }
    }

    /** The handshake, up to the client's Finished waiting to be sent, from the client's [first] flight. */
    internal fun completeHandshake(
        pair: QuichePairByHand,
        first: List<Datagram>,
    ) {
        var toServer = first
        repeat(HANDSHAKE_ROUNDS) {
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(toServer, pair.server)
            val toClient = pair.sends(pair.server)
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(toClient, pair.client)
            if (pair.established(pair.client)) return
            toServer = pair.sends(pair.client)
        }
        error("the client had not completed its handshake after $HANDSHAKE_ROUNDS rounds")
    }

    /** The typed error quiche holds for [code], as the stack reports it. */
    fun typed(code: Long): QuicError = QuicError.fromTransportCode(code)

    private const val HANDSHAKE_ROUNDS = 16
}
