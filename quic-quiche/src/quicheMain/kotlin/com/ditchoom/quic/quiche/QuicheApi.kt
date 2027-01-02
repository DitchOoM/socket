package com.ditchoom.quic.quiche

import com.ditchoom.quic.QUIC_MAX_CONN_ID_LEN
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicTransportError
import com.ditchoom.quic.fold
import kotlin.time.Duration

/**
 * Platform-agnostic interface for quiche's C API.
 *
 * All data passes as native addresses — no byte array copies anywhere.
 * Opaque quiche handles use value classes ([QuicheConfig], [QuicheConn], etc.)
 * for compile-time type safety at zero runtime cost.
 *
 * Platform implementations decode format-specific results into common Kotlin types:
 * - [StreamRecvResult] replaces packed Long (JNI) or output params (cinterop)
 * - [Duration] replaces raw nanosecond Long with platform-specific "no timeout" sentinel
 * - [QuicStreamId] replaces raw Long stream identifiers
 * - [QuicError] replaces raw app-boolean + error-code pairs
 *
 * Buffer allocation/pooling is the caller's responsibility via [com.ditchoom.buffer.BufferFactory].
 *
 * Implementations:
 * - JVM (JDK < 21): `JniQuicheApi` — JNI external calls
 * - JVM (JDK 21+): `FfmQuicheApi` — FFM downcalls
 * - Linux/Native: `CinteropQuicheApi` — K/N cinterop
 */
internal interface QuicheApi {
    // --- Config ---

    fun configNew(version: Int): QuicheConfig

    fun configFree(config: QuicheConfig)

    fun configSetApplicationProtos(
        config: QuicheConfig,
        protosAddr: Long,
        protosLen: Int,
    ): Int

    fun configSetMaxIdleTimeout(
        config: QuicheConfig,
        timeout: Long,
    )

    fun configSetMaxRecvUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    )

    fun configSetMaxSendUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    )

    fun configSetInitialMaxData(
        config: QuicheConfig,
        v: Long,
    )

    /** The RTT quiche assumes before its first sample (`quiche_config_set_initial_rtt`, a patched-in export). */
    fun configSetInitialRtt(
        config: QuicheConfig,
        nanos: Long,
    )

    /**
     * Offers multipath (RFC 10069) and allows the peer path ids up to [largest] (`quiche_config_offer_multipath`, a patched-in export,
     * as all of multipath). Both ends have to offer it. Returns 0, or a negative quiche error for more than quiche keeps.
     */
    fun configOfferMultipath(
        config: QuicheConfig,
        largest: MultipathId,
    ): Int

    fun configSetInitialMaxStreamDataBidiLocal(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetInitialMaxStreamDataBidiRemote(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetInitialMaxStreamDataUni(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetInitialMaxStreamsBidi(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetInitialMaxStreamsUni(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetDisableActiveMigration(
        config: QuicheConfig,
        v: Boolean,
    )

    fun configSetActiveConnectionIdLimit(
        config: QuicheConfig,
        v: Long,
    )

    fun configVerifyPeer(
        config: QuicheConfig,
        v: Boolean,
    )

    fun configEnablePacing(
        config: QuicheConfig,
        v: Boolean,
    )

    fun configSetMaxPacingRate(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetCcAlgorithm(
        config: QuicheConfig,
        algo: Int,
    )

    fun configEnableHystart(
        config: QuicheConfig,
        v: Boolean,
    )

    fun configSetInitialCongestionWindowPackets(
        config: QuicheConfig,
        packets: Long,
    )

    fun configSetMaxConnectionWindow(
        config: QuicheConfig,
        v: Long,
    )

    fun configSetMaxStreamWindow(
        config: QuicheConfig,
        v: Long,
    )

    fun configDiscoverPmtu(
        config: QuicheConfig,
        v: Boolean,
    )

    fun configEnableEarlyData(config: QuicheConfig)

    /**
     * Set the key that encrypts the session tickets this config's server issues
     * (`quiche_config_set_ticket_key`): [keyLen] bytes at [keyAddr], which BoringSSL requires to be 48.
     * Returns 0, or a negative quiche error code.
     */
    fun configSetTicketKey(
        config: QuicheConfig,
        keyAddr: Long,
        keyLen: Int,
    ): Int

    /**
     * Set the stateless reset token (`quiche_config_set_stateless_reset_token`, RFC 9000 §10.3) a server advertises
     * for the first connection id of each connection it next accepts from [config]: the 16 bytes at [tokenAddr]. quiche
     * copies them into the connection at `quiche_accept`, so a server sets the token of each id before accepting it.
     */
    fun configSetStatelessResetToken(
        config: QuicheConfig,
        tokenAddr: Long,
    )

    fun configGrease(
        config: QuicheConfig,
        v: Boolean,
    )

    // --- Connection ---

    fun connect(
        serverNameAddr: Long,
        serverNameLen: Int,
        scidAddr: Long,
        scidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ): QuicheConn

    fun connFree(conn: QuicheConn)

    fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int

    fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int

    /**
     * A packet number of the path that carries (`quiche_conn_path_answers`, a patched-in export): [which] is [PATH_NEXT_NUMBER] or
     * [PATH_ANSWERED_TO]. `UINT64_MAX`, a signed -1, without an active path.
     */
    fun connPathAnswers(
        conn: QuicheConn,
        which: Int,
    ): Long

    /**
     * [connSend] for what leaves from [fromAddr] alone (`quiche_conn_send_on_path`, to any peer address): the next datagram of a path whose
     * local address that is, in the order [connSend] would write them, or `QUICHE_ERR_DONE` where no such path has one. What the other paths
     * owe stays with quiche, which still decides what goes into it: their timers run on and their probes stay owed.
     */
    fun connSendFrom(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        fromAddr: Long,
        fromLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int

    /**
     * Read from a QUIC stream. Returns a [StreamRecvResult] that indicates data, done, or error.
     * Implementations decode the platform-specific result format (packed Long on JNI,
     * output parameters on cinterop) into this common type.
     */
    fun connStreamRecv(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult

    /**
     * [connStreamRecv] as a primitive: a stream read on the core's hot path allocates no result object. Backends
     * override it to decode quiche's answer straight into the [StreamRecvStep].
     */
    fun connStreamRecvStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep = StreamRecvStep.of(connStreamRecv(conn, streamId, buf, bufLen))

    /**
     * Write to a QUIC stream. Returns a [StreamSendResult] carrying the raw quiche return plus the peer's
     * application error code (when the peer aborted the stream and the backend exposes `out_error_code`).
     */
    fun connStreamSend(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendResult

    /**
     * [connStreamSend] as a primitive: a stream write on the core's hot path allocates no result object. Backends
     * override it to decode quiche's answer straight into the [StreamSendStep].
     */
    fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep = StreamSendStep.of(connStreamSend(conn, streamId, buf, bufLen, fin))

    /**
     * Bytes [streamId] can take right now (`quiche_conn_stream_capacity`): > 0 when a write would be
     * accepted, 0 when flow control is full, negative quiche error when the stream can no longer be written
     * (finished, stopped, reset).
     */
    fun connStreamCapacity(
        conn: QuicheConn,
        streamId: QuicStreamId,
    ): Long

    /**
     * How many more locally-initiated bidirectional streams the peer currently lets this endpoint open
     * (`quiche_conn_peer_streams_left_bidi`): the peer's latest MAX_STREAMS (or its
     * `initial_max_streams_bidi`) minus the streams already opened. Rises when a MAX_STREAMS frame
     * arrives, which is what wakes an `openStream()` waiting at the limit.
     */
    fun connPeerStreamsLeftBidi(conn: QuicheConn): Long

    /** The unidirectional mirror of [connPeerStreamsLeftBidi] (`quiche_conn_peer_streams_left_uni`). */
    fun connPeerStreamsLeftUni(conn: QuicheConn): Long

    /**
     * Shut down one [direction] of [streamId] with application error code [err]
     * (`quiche_conn_stream_shutdown`): [direction] 0 = read (sends STOP_SENDING), 1 = write (sends
     * RESET_STREAM). Returns 0 on success or a negative quiche error code.
     */
    fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int

    /**
     * Sets how [streamId] is scheduled against the connection's other streams (`quiche_conn_stream_priority`): [urgency]
     * is quiche's `u8`, lower sent first, of which this library uses `0..7` (RFC 9218); [incremental] says whether the
     * stream shares its urgency's turns with the other incremental streams (true) or is sent whole, in creation order,
     * before the next of its urgency (false). The flag belongs to the stream, not the connection. Returns 0 on success
     * (also for a stream already collected) or a negative quiche error code.
     */
    fun connStreamPriority(
        conn: QuicheConn,
        streamId: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int

    // --- Unreliable datagrams (RFC 9221) ---

    /** Enable DATAGRAM frames on the config with the given receive/send queue lengths. */
    fun configEnableDgram(
        config: QuicheConfig,
        enabled: Boolean,
        recvQueueLen: Long,
        sendQueueLen: Long,
    )

    /**
     * Send one datagram from [buf]. Returns the number of bytes written (== [bufLen] on success),
     * or a negative quiche error code (`QUICHE_ERR_DONE` when the send queue is full).
     */
    fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /**
     * Receive one datagram into [buf]. Decoded like [connStreamRecv]: [StreamRecvResult.Data] (always
     * `fin = false` — datagrams have no stream end), [StreamRecvResult.Done] when none is queued, or
     * [StreamRecvResult.Error] on a negative quiche code.
     */
    fun connDgramRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult

    /**
     * [connDgramRecv] as a primitive: a datagram read on the core's hot path allocates no result object. The answer is
     * [StreamRecvStep.fold]'s `more` with the datagram's length, or `nothingYet` when none is queued.
     */
    fun connDgramRecvStep(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep = StreamRecvStep.of(connDgramRecv(conn, buf, bufLen))

    /**
     * The payload one [connDgramSend] can carry on the current path, or [NO_DATAGRAM_ROOM] when datagrams cannot be
     * sent: datagrams are off locally, or the peer never advertised `max_datagram_frame_size`. (Wraps
     * `dgram_max_writable_len`.)
     */
    fun connDgramMaxWritableBytes(conn: QuicheConn): Int

    /**
     * Drops every datagram quiche's send queue holds, none of which is sent; returns how many. (Wraps
     * `dgram_send_queue_len` and `dgram_purge_outgoing`.)
     */
    fun connDgramPurgeOutgoing(conn: QuicheConn): Int

    /** The datagrams quiche's send queue holds, not yet written into a packet. (Wraps `dgram_send_queue_len`.) */
    fun connDgramSendQueueLen(conn: QuicheConn): Int

    /** The datagrams quiche's receive queue holds, not yet read. (Wraps `dgram_recv_queue_len`.) */
    fun connDgramRecvQueueLen(conn: QuicheConn): Int

    /** True when at least one datagram is queued for receive. (Wraps `dgram_recv_front_len`.) */
    fun hasReadableDgram(conn: QuicheConn): Boolean

    fun connIsEstablished(conn: QuicheConn): Boolean

    /**
     * Whether the handshake is confirmed (RFC 9001 §4.1.2; `quiche_conn_is_handshake_confirmed`, a
     * patched-in export). A server confirms when it completes; a client when HANDSHAKE_DONE arrives or the
     * server acknowledges one of its 1-RTT packets, one round trip after [connIsEstablished] turns true.
     */
    fun connIsHandshakeConfirmed(conn: QuicheConn): Boolean

    /**
     * Starts a key update now (RFC 9001 §6.1; `quiche_conn_initiate_key_update`, a patched-in export). False while one
     * may not start: the handshake is unconfirmed, an update is still being answered, or no packet sealed with the
     * current key has been acknowledged. quiche starts updates itself before a key reaches its AEAD limit.
     */
    fun connInitiateKeyUpdate(conn: QuicheConn): Boolean

    /** The key updates the connection went through, started by either side (`quiche_conn_key_updates`, a patched-in export). */
    fun connKeyUpdates(conn: QuicheConn): Long

    /**
     * Caps every PTO interval at [ceiling] and re-arms the loss-detection timer (`quiche_conn_set_handshake_pto_ceiling`,
     * a patched-in export). quiche's own smaller PTO still wins. Each path holds the ceiling until its first RTT sample
     * in the application space after confirmation releases it; a released path ignores later ceilings.
     */
    fun connSetHandshakePtoCeiling(
        conn: QuicheConn,
        ceiling: PtoCeiling,
    )

    /**
     * Whether the active path still holds the ceiling of [connSetHandshakePtoCeiling]
     * (`quiche_conn_handshake_pto_ceiling_held`, a patched-in export).
     */
    fun connHandshakePtoCeilingHeld(conn: QuicheConn): Boolean

    fun connIsClosed(conn: QuicheConn): Boolean

    /** `quiche_conn_is_draining`: quiche sent its CONNECTION_CLOSE, or read the peer's, and sends nothing more. */
    fun connIsDraining(conn: QuicheConn): Boolean

    fun connIsTimedOut(conn: QuicheConn): Boolean

    // --- Session resumption and 0-RTT (RFC 8446 §2.2, RFC 9001 §4.6) ---
    // No defaults: a backend that did not bind these would resume nothing and say nothing, so every
    // implementation states what it reports.

    /**
     * Offer a serialized session for resumption (`quiche_conn_set_session`) — [bufLen] bytes at [buf],
     * as [connSession] produced them. Valid only on a client connection before its first send or
     * receive. Returns 0, or a negative quiche error code when quiche cannot use the bytes.
     */
    fun connSetSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /**
     * Copy the connection's serialized session (`quiche_conn_session`) into [buf]: the TLS session from
     * the server's latest NewSessionTicket plus the server's transport parameters. Same snprintf-style
     * contract as [connPeerCert]; `0` means no ticket has arrived.
     */
    fun connSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    // --- NEW_TOKEN (RFC 9000 §8.1.3), patched-in exports. Token format and crypto stay the caller's. ---

    /**
     * A client's address-validation token for every Initial of [conn] (`quiche_conn_set_token`): [bufLen] bytes at
     * [buf]. Only before the first send. Returns 0 or a negative quiche error code.
     */
    fun connSetToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /**
     * Moves the newest NEW_TOKEN token [conn] received and has not handed out into [buf] (`quiche_conn_take_new_token`).
     * Returns its length, `QUICHE_ERR_DONE` when none waits, `QUICHE_ERR_BUFFER_TOO_SHORT` (nothing taken) when it does
     * not fit [bufLen].
     */
    fun connTakeNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /** A server queues a NEW_TOKEN frame carrying [bufLen] bytes at [buf] (`quiche_conn_send_new_token`). */
    fun connSendNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /** A server's client proved its address with a token: no anti-amplification limit (`quiche_conn_set_peer_address_validated`). */
    fun connSetPeerAddressValidated(conn: QuicheConn): Int

    /** Whether the handshake resumed a session (`quiche_conn_is_resumed`). */
    fun connIsResumed(conn: QuicheConn): Boolean

    /**
     * Whether the handshake is in progress and far enough along to send or receive 0-RTT data
     * (`quiche_conn_is_in_early_data`).
     */
    fun connIsInEarlyData(conn: QuicheConn): Boolean

    /**
     * BoringSSL's `ssl_early_data_reason_t` for the connection (`quiche_conn_early_data_reason`, a
     * patched-in export): why 0-RTT was accepted or not. Decoded by [QuicEarlyDataReason].
     */
    fun connEarlyDataReason(conn: QuicheConn): Int

    /**
     * A client whose server rejects its 0-RTT keeps none of it: its packets in flight are discarded and every stream it
     * opened is forgotten, for the caller to replay (`quiche_conn_reset_streams_on_early_data_reject`, a patched-in
     * export). Before the first send.
     */
    fun connResetStreamsOnEarlyDataReject(conn: QuicheConn)

    /**
     * Whether any stream still has data, or a FIN, this endpoint wrote and the peer has not acknowledged
     * (`quiche_conn_stream_data_unacknowledged`, a patched-in export). A send side the peer stopped, or
     * this endpoint shut down, owes nothing. What a graceful close waits for.
     */
    fun connStreamDataUnacknowledged(conn: QuicheConn): Boolean

    /**
     * One count of [stream]'s send side (`quiche_conn_stream_send_count`, a patched-in export): [which] is
     * [STREAM_COUNT_WRITTEN] (the highest offset the application wrote), [STREAM_COUNT_SENT] (the highest offset put in
     * a packet), [STREAM_COUNT_ACKED] (the contiguous prefix the peer acknowledged) or [STREAM_COUNT_OWED] (1 while the peer owes an
     * acknowledgement of data or of our FIN, else 0). The first three are kept across a reset
     * of the send side, as they stood at the reset; nothing is owed after one. [NO_STREAM_COUNT] for a stream quiche no longer holds, which carried
     * nothing unacknowledged. Same threading contract as [connStats]. A default of [NO_STREAM_COUNT] for a backend with no
     * such export.
     */
    fun connStreamSendCount(
        conn: QuicheConn,
        stream: Long,
        which: Int,
    ): Long = NO_STREAM_COUNT

    /**
     * Ack-eliciting packets this connection received after a gap of at least two packet numbers in their
     * space (`quiche_conn_recv_gaps`, a patched-in export): a loss or a reorder, RFC 9000 §13.2.1's
     * immediate-ACK trigger. A gap of one is not counted: quiche itself skips single numbers. Monotonic over the connection's life, over all packet-number
     * spaces. The receive-side loss evidence [connLossEvidence] cannot give: that counts packets this
     * endpoint sent. Read once per loop turn by the ACK hold (`AckHoldReads`), so every backend answers without
     * allocating. **No default**, like [connLossEvidence]. Same threading contract as [connStats].
     */
    fun connRecvGaps(conn: QuicheConn): Long

    /**
     * How many packet numbers this endpoint skipped so far (`quiche_conn_skipped_numbers`, a patched-in export; RFC 9000 §21.4):
     * what quiche drew, read after the fact by a connection that records itself. Nothing sets it.
     */
    fun connSkippedNumbers(conn: QuicheConn): Long

    /**
     * How many bytes of stream data the peer may still send on the connection, with the MAX_DATA that is due (`quiche_conn_recv_room`, a
     * patched-in export): 0 once what it sent and nobody read fills the connection's window. Read once per serve, so every backend
     * answers without allocating. Same threading contract as [connStats].
     */
    fun connRecvRoom(conn: QuicheConn): Long

    /**
     * Returns the timeout duration until the next quiche timer fires, or `null` if no timeout is set.
     * Implementations normalize platform-specific "no timeout" sentinels (UINT64_MAX on native,
     * negative Long on JVM) into `null`.
     */
    fun connTimeout(conn: QuicheConn): Duration?

    /**
     * [connTimeout] in nanoseconds, with [NO_TIMEOUT_NANOS] for no timeout: a nullable [Duration] is boxed on every
     * call that has a timeout, which the core's hot path may not do. Backends override it to read the raw value.
     */
    fun connTimeoutNanos(conn: QuicheConn): Long = connTimeout(conn)?.inWholeNanoseconds ?: NO_TIMEOUT_NANOS

    fun connOnTimeout(conn: QuicheConn)

    /**
     * Schedule an ack-eliciting packet (a PING) on the active path — `quiche_conn_send_ack_eliciting`.
     * The packet is emitted by the next [connSend] flush; on receipt the peer ACKs it, resetting both
     * endpoints' idle timers. Used to implement reactive keepalive. Returns 0 on success or a negative
     * quiche error code (e.g. `QUICHE_ERR_DONE` when nothing needs sending).
     */
    fun connSendAckEliciting(conn: QuicheConn): Int

    /**
     * The path is usable again after an outage the caller knows of: quiche sends what a PTO would, at its next
     * [connSend] — up to two probe packets with the oldest unacknowledged data, past the congestion window, or a
     * PING when nothing is in flight (`quiche_conn_probe_now`, a patched-in export). Counts no PTO and declares
     * nothing lost. Returns 0 or a negative quiche error code.
     */
    fun connProbeNow(conn: QuicheConn): Int

    /**
     * The path between the sockaddrs at [localAddr] and [peerAddr] will carry nothing more (a client's socket moved
     * away from it): every frame it still owes the peer is queued for retransmission on the active path, at the next
     * [connSend] (`quiche_conn_requeue_path`, a patched-in export). Returns the number of frames moved, or a negative
     * quiche error code (`QUICHE_ERR_INVALID_STATE` for the active path or no path at the 4-tuple).
     */
    fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int

    /**
     * Close the connection with the given [error].
     * Implementations decompose [QuicError] into the C API's `app` flag and [closeCode]. The reason phrase is the [reasonLen] bytes of UTF-8 at
     * [reasonAddr], which quiche copies; no reason is 0 bytes at address 0.
     */
    fun connClose(
        conn: QuicheConn,
        error: QuicError,
        reasonAddr: Long,
        reasonLen: Int,
    ): Int

    /**
     * Copy the peer's TLS **leaf** certificate DER (`quiche_conn_peer_cert`) into the native buffer at
     * [buf] (capacity [bufLen] bytes), used for `serverCertificateHashes` leaf-hash pinning. Returns:
     * - `0` — the peer presented no certificate (e.g. `verify_peer` was off and none was sent, or this
     *   is called before the handshake processed the peer's certificate);
     * - `N in 1..bufLen` — the DER length; the first `N` bytes of [buf] hold the certificate;
     * - `N > bufLen` — the DER length, but **nothing was copied** (it did not fit); the caller must
     *   re-allocate [buf] to at least `N` bytes and call again (snprintf-style two-pass read).
     *
     * The DER lives in quiche-owned memory valid only for [conn]'s lifetime, so it is copied out here.
     * quiche is single-threaded — call this only from the connection's turn.
     */
    fun connPeerCert(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /**
     * Copies why the peer's certificate was refused in the handshake into [buf] when it fits in [bufLen] (`quiche_conn_peer_refusal`, a patched-in
     * export); its length either way, 0 unless it was. `peerRefusalIn` reads it.
     */
    fun connPeerRefusal(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int

    /**
     * Copy certificate [index] of the peer's chain (`quiche_conn_peer_cert_chain_at`, a patched-in export;
     * 0 = the leaf, then intermediates in the order sent) into the native buffer at [buf]. Same
     * snprintf-style contract as [connPeerCert]; `0` also means [index] is past the end of the chain.
     *
     * quiche is single-threaded — call this only from the connection's turn.
     */
    fun connPeerCertChainAt(
        conn: QuicheConn,
        index: Int,
        buf: Long,
        bufLen: Int,
    ): Int

    /**
     * Copy the negotiated ALPN protocol (`quiche_conn_application_proto`) into the native buffer at
     * [buf] (capacity [bufLen] bytes). Same snprintf-style contract as [connPeerCert]:
     * - `0` — no protocol negotiated yet (handshake not far enough along). A completed handshake always
     *   has one, so a double whose handshake completes must report it;
     * - `N in 1..bufLen` — the protocol name length; the first `N` bytes of [buf] hold it (ASCII);
     * - `N > bufLen` — the length, but **nothing was copied**; re-allocate and call again. (ALPN
     *   identifiers are at most 255 bytes per RFC 7301, so a 255-byte buffer never needs the retry.)
     *
     * The bytes quiche returns point into conn-owned memory, so they are copied out here. quiche is
     * single-threaded — call this only from the driver loop.
     */
    fun connApplicationProto(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = 0

    /**
     * Copy quiche's **stable** connection trace id (`quiche_conn_trace_id`) into [buf]. Same
     * snprintf-style contract as [connApplicationProto]; `0` also means "this backend does not bind it"
     * (the interface default), which surfaces publicly as a session id the driver derives another way.
     *
     * quiche documents this as "a string uniquely representing the connection". Unlike [connSourceId] it
     * does **not** rotate, which is what makes it usable as the identifier you follow a connection by
     * across a migration.
     */
    fun connTraceId(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = 0

    /**
     * Copy the connection's **current** source connection ID (`quiche_conn_source_id`) into [buf]. Same
     * snprintf-style contract as [connApplicationProto]; `0` also means "this backend does not bind it"
     * (the interface default), which surfaces publicly as
     * [com.ditchoom.quic.QuicWireConnectionId.Unavailable].
     *
     * ⚠️ This **changes over the connection's life** — CIDs rotate, and migration issues a fresh one by
     * design (RFC 9000 §9.5). Read it at the moment you need it; a cached value stops matching the wire.
     */
    fun connSourceId(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = 0

    /**
     * The peer's CONNECTION_CLOSE reason as a typed [QuicError], or `null` if the peer has not closed
     * the connection (we closed first, or it is still open). Maps `quiche_conn_peer_error`, decoding the
     * C API's `is_app` flag + numeric code into the sealed hierarchy — application closes (frame 0x1d) →
     * [QuicError.ApplicationError]; transport closes (frame 0x1c) → [QuicError.fromTransportCode] (which
     * folds the 0x100..0x1ff range into [QuicError.CryptoError]). No stringly errors: the wire code
     * becomes an exhaustive [QuicError], so a remote close surfaces its real reason instead of
     * [QuicError.NoError].
     *
     * quiche is single-threaded — call only from the driver loop. Bound on every real backend (FFM,
     * JNI/Android, cinterop); the interface default returns `null` only for test doubles that don't model
     * a close reason.
     */
    fun connPeerError(conn: QuicheConn): QuicError? = null

    /**
     * What the peer's CONNECTION_CLOSE said: its error, the frame it blamed (a transport close only) and the length of its reason phrase, whose
     * first [reasonCapacity] bytes are copied to [reasonOut]. Reads `quiche_conn_peer_error` and the patched-in
     * `quiche_conn_peer_close_frame_type`. Call only from the driver loop.
     */
    fun connPeerClose(
        conn: QuicheConn,
        reasonOut: Long,
        reasonCapacity: Int,
    ): QuichePeerClose

    /**
     * Our local CONNECTION_CLOSE reason as a typed [QuicError], or `null` if we have not closed locally.
     * Maps `quiche_conn_local_error`. Complements [connPeerError]: when quiche itself tears the
     * connection down (it rejected the peer's transport parameters, the TLS handshake failed, a protocol
     * violation, …) the cause is here, not in the peer error. Same typed decoding as [connPeerError].
     * Bound on every real backend (FFM, JNI/Android, cinterop); the interface default returns `null`
     * only for test doubles that don't model a close reason.
     */
    fun connLocalError(conn: QuicheConn): QuicError? = null

    /**
     * Connection-level statistics (`quiche_conn_stats`) as a typed [QuicConnStats], or `null` on a
     * backend that has not bound the stats FFI (the interface default — test doubles and not-yet-wired
     * backends are automatically fine, per RFC_DETERMINISTIC_SIMULATION.md §5.1 item 5). Bound on FFM,
     * JNI/Android, and cinterop (apple + linux). quiche is single-threaded — call only from the connection's
     * turn.
     */
    fun connStats(conn: QuicheConn): QuicConnStats? = null

    /**
     * What the loop's ACK cadence reads once per turn (`AckHoldReads`): the connection's `lost`
     * plus `retrans` counters from `quiche_conn_stats`, summed over every path, or 0 on a backend that has
     * not bound the stats FFI. The same numbers as [connStats], but answered without building a
     * [QuicConnStats], because this runs on the receive hot path: JNI and FFM read a per-thread scratch,
     * the cinterop backends a `memScoped` out-parameter.
     *
     * **Deliberately has no default.** A default through [connStats] would allocate on every loop turn, so
     * every backend and test double states how it answers. Same threading contract as [connStats].
     */
    fun connLossEvidence(conn: QuicheConn): Long

    /**
     * The bytes of this endpoint's packets that the peer acknowledged, over all paths (`quiche_conn_stats`' `acked_bytes`): it only grows
     * by an acknowledgement quiche decrypted, so it says that what we send arrives. Answered without building a [QuicConnStats], like
     * [connLossEvidence]. **No default**, like that one. Same threading contract as [connStats].
     */
    fun connAckedBytes(conn: QuicheConn): Long

    /**
     * Per-path statistics (`quiche_conn_path_stats`) for the path at [pathIdx]
     * (`0 until` [QuicConnStats.pathsCount]) as a typed [QuicPathStats], or `null` when the backend
     * has not bound the stats FFI **or** quiche reports no path at [pathIdx] (negative return —
     * `QUICHE_ERR_DONE`). Same default/threading contract as [connStats].
     */
    fun connPathStats(
        conn: QuicheConn,
        pathIdx: Long,
    ): QuicPathStats? = null

    /**
     * The peer's transport parameters (`quiche_conn_peer_transport_params`), typed — including the
     * `disable_active_migration` flag [connPeerMigrationPermission] projects for the migration path.
     *
     * **Deliberately has no default.** The other optional accessors above default to `null` because a
     * backend that has not bound them still works; this one must not, because the value it carries is a
     * *silent kill switch*: a wrong or absent answer makes active migration decline with no error
     * anywhere. Making it abstract forces every implementation — real backend and test double alike — to
     * state what it reports, which is the same reason the return type is sealed rather than nullable.
     * All four real backends (FFM, JNI, Apple cinterop, Linux cinterop) bind it.
     *
     * Same threading contract as [connStats]: quiche is single-threaded — driver loop only.
     */
    fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams

    /**
     * Enable qlog tracing on [conn], writing the connection's event log to [path]
     * (`quiche_conn_set_qlog_path`); [title] and [desc] populate the qlog's `title`/`description`
     * header fields. Returns `true` if qlog was enabled.
     *
     * Diagnostics only: the core calls this once per connection — when its capture names a
     * [com.ditchoom.quic.trace.QlogTarget.File] or `QUIC_QLOG_DIR` is set — on the connection's turn right after the connection is created (quiche is single-threaded — it must not be called
     * concurrently with the driver loop). One `.sqlog` file per connection: quiche opens [path] with
     * `create_new`, so a path already on disk is refused (`false`) rather than appended to or overwritten.
     * The interface default is a no-op returning `false`, so test doubles need not implement it; every
     * real backend (FFM, JNI/Android, cinterop) overrides it. Strings (not native addresses) so the JNI
     * backend can `GetStringUTFChars`.
     */
    fun connSetQlogPath(
        conn: QuicheConn,
        path: String,
        title: String,
        desc: String,
    ): Boolean = false

    /**
     * Bytes [conn] logged to the qlog it writes now (`quiche_conn_qlog_bytes`, a patched-in export): the file's length once the
     * library's writer, a thread of its own, has written all of it. 0 without a qlog. Same threading contract as [connSetQlogPath].
     */
    fun connQlogBytes(conn: QuicheConn): Long = 0L

    /**
     * The qlogs [conn] is given from here on are written through (`quiche_conn_qlog_write_through`, a patched-in export): each record is in its
     * file before the connection goes on. Same threading contract as [connSetQlogPath].
     */
    fun connQlogWriteThrough(conn: QuicheConn) = Unit

    /**
     * Waits until every qlog record this process logged before the call is in its file (`quiche_qlog_sync`, a patched-in export), for 2 s at
     * most; false where the writer took longer. Blocks: never on a loop, nor on a caller's thread. True at once where no qlog is written.
     */
    fun qlogSync(): Boolean = true

    /**
     * Whether this library was built WITHOUT qlog, asked of the library itself: the shipped `libquiche` is, and its
     * `quiche_conn_set_qlog_path` stub answers `true` to the empty path, which a qlog build refuses (it cannot create a file
     * named "", and it fails before it reads the connection). Neither reads the connection, so the handle passed is a
     * placeholder, never a live one. `true` means [connSetQlogPath] can never succeed in this process, so a `false` from it
     * was not a path quiche could not open. A test double (default [connSetQlogPath]) says `false`.
     */
    fun qlogBuiltOut(): Boolean = connSetQlogPath(QuicheConn(PLACEHOLDER_HANDLE), "", "", "")

    /**
     * Install the TLS key-log callback on [config] (`quiche_config_log_keys`). Writes nothing by itself:
     * a connection built from [config] writes its secrets only once [connSetKeylogPath] names a file.
     * Default no-op for test doubles, like [connSetQlogPath].
     */
    fun configLogKeys(config: QuicheConfig) {}

    /**
     * Append [conn]'s TLS traffic secrets to [path] in SSLKEYLOGFILE format (`quiche_conn_set_keylog_path`),
     * which decrypts the connection for anyone holding the file. Returns `false` when [path] cannot be
     * opened. Same threading contract and default as [connSetQlogPath]; must precede the connection's
     * first packet in either direction, or the handshake's secrets are never written.
     */
    fun connSetKeylogPath(
        conn: QuicheConn,
        path: String,
    ): Boolean = false

    // --- Path migration ---

    /**
     * Probe the given path for reachability (`quiche_conn_probe_path`). Returns a [ProbeOutcome]:
     * [ProbeOutcome.Probed] with the destination CID sequence number quiche **linked to the new
     * path** on success, or [ProbeOutcome.Rejected] with the raw quiche error code on failure.
     *
     * The sequence number is a return value rather than an out-param because it is not diagnostic —
     * it is a resource the caller now owns. See [ProbeOutcome] for why a driver that cannot see it
     * leaks one connection ID per failed migration.
     */
    fun connProbePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): ProbeOutcome

    /**
     * [connProbePath] (`quiche_conn_probe_path_with`, a patched-in export), and two things about the path probed: its
     * RTT estimate, while it has no sample, starts from [initialRttNanos] (zero keeps the configured one), and its
     * next packet, the one carrying the PATH_CHALLENGE, is a probe the congestion window does not hold.
     */
    fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome

    /**
     * Supply a spare source connection ID to the peer (`quiche_conn_new_scid`). quiche does
     * not auto-issue CIDs — without this the peer never gets a NEW_CONNECTION_ID and has no
     * spare destination CID to migrate to. [scidAddr] points at a [scidLen]-byte CID,
     * [resetTokenAddr] at a 16-byte stateless-reset token; the issued sequence number is
     * written to [seqOut]. Returns the sequence number (>= 0) or a negative quiche error.
     */
    fun connNewScid(
        conn: QuicheConn,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int

    /**
     * Migrate the connection to the given local/peer path (`quiche_conn_migrate`). Returns a
     * [MigrateOutcome]: [MigrateOutcome.Migrated] with the new path's DCID sequence number on
     * success, or [MigrateOutcome.Rejected] with the raw quiche error code on failure.
     */
    fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome

    /**
     * Migrate the connection's source (local) address only. Returns 0 on success or a negative
     * quiche error code. [seqOut] is the native address of a `uint64_t` buffer the implementation
     * writes the migrated path's sequence number to.
     */
    fun connMigrateSource(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ): Int

    /** Returns the number of source connection IDs that are available to migrate to. */
    fun connAvailableDcids(conn: QuicheConn): Long

    /**
     * Retire the destination connection ID with sequence number [dcidSeq]
     * (`quiche_conn_retire_dcid`) — RFC 9000 §9.5: after migrating, retire the CID used on the old
     * path. Returns 0 on success or a negative quiche error code.
     */
    fun connRetireDcid(
        conn: QuicheConn,
        dcidSeq: Long,
    ): Int

    /**
     * What quiche holds of the path at the local/peer 4-tuple (`quiche_conn_path_state`, a patched-in export), as a number
     * [com.ditchoom.quic.quiche.core.path.PathStanding.of] reads.
     */
    fun connPathState(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int

    /**
     * Retire the destination connection ID quiche links to the path between the sockaddrs at [localAddr] and [peerAddr]
     * now (`quiche_conn_retire_path_dcid`, a patched-in export): a peer's Retire Prior To may have moved the path onto
     * another id since it was made. Returns 0, `QUICHE_ERR_DONE` when the path holds none, or a negative quiche error
     * (`QUICHE_ERR_INVALID_STATE` for no path at the 4-tuple).
     */
    fun connRetirePathDcid(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int

    /** Returns the number of source connection IDs that are still left to be provided to the peer. */
    fun connScidsLeft(conn: QuicheConn): Long

    /**
     * How many source connection IDs the peer has retired and quiche has not yet handed back
     * (`quiche_conn_retired_scids`).
     *
     * The counterpart to [connNewScid]: an endpoint that issues CIDs must also learn which ones the
     * peer has stopped using, because *its own routing table* is what decides whether a datagram
     * reaches this connection at all. quiche removes a retired CID from its internal table the moment
     * it processes the peer's RETIRE_CONNECTION_ID; anything still mapping that CID to this connection
     * outlives quiche's own view of it, and a packet arriving on it is then delivered to a connection
     * that no longer recognises it — which quiche reports as a protocol violation and closes over.
     * Reading this on every established wake is what keeps the two views from diverging.
     *
     * Defaults to 0 — the [connStats]/[connPeerError] default-for-test-doubles convention. A backend
     * that has not bound the accessor reports "nothing retired", which is also the correct answer for
     * a connection whose peer has retired nothing.
     */
    fun connRetiredScids(conn: QuicheConn): Int = 0

    /**
     * Drain every retired source connection ID into [out], returning how many were written.
     *
     * `quiche_conn_retired_scid_iter` **drains** — the ids it yields are removed from quiche's list,
     * so a caller that fails to record one has lost it permanently. That is why the count comes from
     * [connRetiredScids] first and sizes this call: both run on the driver coroutine, which is the
     * only thread allowed to touch the connection, so nothing can retire an id in between and the
     * count is exact.
     *
     * [out] points at [maxIds] slots of `1 + QUIC_MAX_CONN_ID_LEN` bytes; each slot is the id's length
     * in its first byte followed by that many id bytes. One flat buffer with a length prefix rather
     * than a second out-param for the lengths: a connection ID is at most 20 bytes (RFC 9000 §5.1), so
     * a byte holds any length, and there is no integer width or endianness to agree on across four
     * backends.
     *
     * Returns the number the iterator **yielded**, not the number written: `min(result, maxIds)` slots
     * are valid, and a result greater than [maxIds] says exactly how many ids were lost for want of
     * space. Sizing from [connRetiredScids] makes that unreachable; reporting it rather than clamping
     * is what would make a broken assumption inspectable instead of silent.
     */
    fun connDrainRetiredScids(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int = 0

    /**
     * How many source connection IDs quiche currently considers active (`quiche_conn_active_scids`).
     *
     * The **read** counterpart to [connRetiredScids]. The CID *write* API — [connNewScid] to issue,
     * [connRetireDcid] to retire, [connDrainRetiredScids] to learn what the peer retired — says nothing
     * about what quiche believes the live set actually **is**. Without this second opinion a divergence
     * between quiche's table and our own routing map is structurally invisible rather than merely rare:
     * drift shows up as a dropped packet or a path slot pinned forever, long after the moment it
     * happened.
     *
     * Defaults to 0 — the [connStats]/[connPeerError] default-for-test-doubles convention.
     */
    fun connActiveScids(conn: QuicheConn): Int = 0

    /**
     * What a client's push-out of its own source ids is decided on, read from quiche (`quiche_conn_socket_own_ids`, a
     * patched-in export): see [OwnIdFacts]. Defaults to [OwnIdFacts.UNKNOWN], which pushes nothing.
     */
    fun connOwnIds(conn: QuicheConn): OwnIdFacts = OwnIdFacts.UNKNOWN

    /**
     * Copy quiche's **current** source connection IDs into [out], returning how many were yielded.
     *
     * Same slot layout as [connDrainRetiredScids] — [maxIds] slots of `1 + QUIC_MAX_CONN_ID_LEN`
     * bytes, each the id's length in its first byte followed by that many id bytes — and the same
     * "returns what the iterator yielded, not what was written" contract, so a result greater than
     * [maxIds] says exactly how many did not fit.
     *
     * **Unlike [connDrainRetiredScids], this does not drain.** `quiche_conn_source_ids` is a plain
     * read: calling it is side-effect free and repeatable, which is what makes it usable as a
     * reconciliation oracle on every wake. The verbs differ in the names for that reason — a caller
     * that mistook the drain for a read would lose ids permanently, and the two must never be
     * confused at a call site.
     *
     * Size the buffer from [connActiveScids]; both run on the driver coroutine, the only thread
     * allowed to touch the connection, so nothing can change the set in between.
     */
    fun connReadSourceIds(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int = 0

    /**
     * Poll and CONSUME the next path event (frees it before returning). Returns the
     * event type, or null if none pending. For every type except
     * [QuichePathEventType.ReusedSourceConnectionId], fills the caller-provided
     * sockaddr_storage native buffers [localOut]/[peerOut] and the socklen_t out-words
     * [localLenOut]/[peerLenOut] with the event's local/peer addresses
     * ([QuichePathEventType.PmtuUpdated]'s PMTU value itself is not surfaced). For
     * ReusedSourceConnectionId the type is returned but addresses are NOT surfaced
     * (its extra old/new-tuple + CID-seq fields are out of scope this slice); set
     * both length out-words to 0 in that case.
     */
    fun connPathEventNext(
        conn: QuicheConn,
        localOut: Long,
        localLenOut: Long,
        peerOut: Long,
        peerLenOut: Long,
    ): QuichePathEventType?

    // --- Multipath (RFC 10069) ---

    /** The largest path id both ends allow now ([PathIdLimit.Without] until the handshake agreed on multipath). */
    fun connMaxPathId(conn: QuicheConn): PathIdLimit

    /** How many more of our connection ids the peer takes for [path]. */
    fun connScidsLeftOnPath(
        conn: QuicheConn,
        path: MultipathId,
    ): Long

    /**
     * Gives the peer one of our connection ids for [path]: the [scidLen] bytes at [scidAddr], with the 16-byte stateless reset token at
     * [resetTokenAddr]. The answer is the id's number, which is counted for that path alone.
     */
    fun connNewScidOnPath(
        conn: QuicheConn,
        path: MultipathId,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
    ): QuicheNumber

    /** A client opens a path between two sockaddrs. Its round trip is taken for [initialRttNanos] until measured; 0 keeps the configured one. */
    fun connOpenPath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): PathOpening

    /** Says which path carries from now on. Returns 0, or a negative quiche error for a path that is not open or not proven. */
    fun connCarryOnPath(
        conn: QuicheConn,
        order: CarryOrder,
    ): Int

    /** Ends [path], telling the peer [errorCode]; what it owed goes out on another. Returns 0 or a negative quiche error. */
    fun connAbandonPath(
        conn: QuicheConn,
        path: MultipathId,
        errorCode: Long,
    ): Int

    /** Tells the peer what to use [path] for. Returns 0 or a negative quiche error. */
    fun connSetPathWish(
        conn: QuicheConn,
        path: MultipathId,
        wish: PathWish,
    ): Int

    /**
     * From now on what is sent on a stream of the peer's leaves on the path its last bytes came on, while that one answers. Returns 0, or a
     * negative quiche error without multipath.
     */
    fun connAnswerWhereAsked(conn: QuicheConn): Int

    /**
     * Writes a row of [PATH_ROW_BYTES] bytes at [out] for each of the first [maxPaths] open paths, as [PathRows] reads them, and answers how
     * many paths are open, which may be more than fit.
     */
    fun connPaths(
        conn: QuicheConn,
        out: Long,
        maxPaths: Int,
    ): Int

    // --- Server-side ---

    fun configLoadCertChainFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int

    fun configLoadPrivKeyFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int

    /**
     * Gives the config the certificate chain (PEM, leaf first) at [chainAddr] and the private key (PEM) at [keyAddr]
     * (`quiche_config_use_pem_identity`, a patched-in export). Both are read in place and not kept; BoringSSL wipes what it parsed them
     * into as it frees it. 0, or the number of quiche's `IdentityFault`: 1 unreadable, 2 no certificate or no key, 4 a key of a kind TLS
     * cannot use, 5 the key is not the leaf's.
     */
    fun configUsePemIdentity(
        config: QuicheConfig,
        chainAddr: Long,
        chainLen: Int,
        keyAddr: Long,
        keyLen: Int,
    ): Int

    /**
     * [configUsePemIdentity] from the PKCS#12 store at [storeAddr], opened with the NUL-terminated UTF-8 password at [passwordAddr]
     * (`quiche_config_use_pkcs12_identity`, a patched-in export). 3 is a wrong password.
     */
    fun configUsePkcs12Identity(
        config: QuicheConfig,
        storeAddr: Long,
        storeLen: Int,
        passwordAddr: Long,
    ): Int

    /**
     * Trusts the certificates of the PEM text at [pemAddr] as authorities (`quiche_config_trust_own_roots`, a patched-in export), beside those
     * loaded from files and in place of those of an earlier call. Each ends a path, whoever signed it. The text is read in place and not kept.
     * 0, or the number of quiche's `IdentityFault`: 1 unreadable, 2 no certificate.
     */
    fun configTrustOwnRoots(
        config: QuicheConfig,
        pemAddr: Long,
        pemLen: Int,
    ): Int

    /**
     * A verified peer has to have one of the [count] keys whose SHA-256 are at [hashesAddr], 32 bytes each (`quiche_config_pin_peer_keys`, a
     * patched-in export): on the path that was verified, or, [ownCertificateAlone], as the key of its own certificate, with nothing else looked at.
     * False when there is none, and then no peer is accepted.
     */
    fun configPinPeerKeys(
        config: QuicheConfig,
        hashesAddr: Long,
        count: Int,
        ownCertificateAlone: Boolean,
    ): Boolean

    /** The server's certificate may be for any name; the name dialled is still sent (`quiche_config_skip_server_name`, a patched-in export). */
    fun configSkipServerName(config: QuicheConfig)

    /**
     * Load trusted CA certificates from a PEM bundle file as the verification anchors
     * (`quiche_config_load_verify_locations_from_file`). [pathAddr] is the native address
     * of a NUL-terminated path string. Returns 0 on success, negative on error.
     */
    fun configLoadVerifyLocationsFromFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int

    /**
     * Load every CA certificate of a hashed directory (`c_rehash` layout) as verification anchors
     * (`quiche_config_load_verify_locations_from_directory`). [pathAddr] is the native address of a NUL-terminated
     * path string. Returns 0 on success, negative on error.
     */
    fun configLoadVerifyLocationsFromDirectory(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int

    fun headerInfo(
        buf: Long,
        bufLen: Int,
        dcil: Int,
        versionOut: Long,
        typeOut: Long,
        scidOut: Long,
        scidLenOut: Long,
        dcidOut: Long,
        dcidLenOut: Long,
        tokenOut: Long,
        tokenLenOut: Long,
    ): Int

    fun accept(
        scidAddr: Long,
        scidLen: Int,
        odcidAddr: Long,
        odcidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ): QuicheAccept

    fun negotiateVersion(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        outAddr: Long,
        outLen: Int,
    ): Int

    /**
     * `quiche_retry`: writes a Retry packet for the Initial whose source id is at [scidAddr] and destination id at
     * [dcidAddr], naming [newScidAddr] as the id the client must use next and carrying the token at [tokenAddr].
     * Returns the packet's length, or a negative error.
     */
    fun retry(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        newScidAddr: Long,
        newScidLen: Int,
        tokenAddr: Long,
        tokenLen: Int,
        version: Int,
        outAddr: Long,
        outLen: Int,
    ): Int

    /**
     * `quiche_refuse`, a patched-in export: writes the Initial that refuses the one whose source id is at [scidAddr] and
     * destination id at [dcidAddr] with a CONNECTION_CLOSE carrying [errorCode]. Returns the packet's length, or a negative error.
     */
    fun refuse(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        version: Int,
        errorCode: Long,
        outAddr: Long,
        outLen: Int,
    ): Int

    // --- Stream iteration ---

    /** Get iterator over readable streams. Check [QuicheStreamIter.isExhausted] before iterating. */
    fun connReadable(conn: QuicheConn): QuicheStreamIter

    /** Get iterator over writable streams. Check [QuicheStreamIter.isExhausted] before iterating. */
    fun connWritable(conn: QuicheConn): QuicheStreamIter

    /**
     * The next stream quiche marked writable since it was last handed out, its mark taken
     * (`quiche_conn_stream_writable_next`), or -1 when none is marked. A stream the peer stopped is marked too.
     */
    fun connStreamWritableNext(conn: QuicheConn): Long

    /**
     * Advance stream iterator. Returns the next [QuicStreamId], or `null` when exhausted.
     * Implementations handle the output-parameter pattern internally.
     */
    fun streamIterNext(iter: QuicheStreamIter): QuicStreamId?

    /** [streamIterNext] as a primitive: a [QuicStreamId] in a nullable is boxed on every step. Backends override it. */
    fun streamIterNextId(iter: QuicheStreamIter): NextStream = streamIterNext(iter)?.let { NextStream.of(it) } ?: NextStream.End

    fun streamIterFree(iter: QuicheStreamIter)

    // --- Helpers ---

    fun recvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): QuicheRecvInfo

    fun recvInfoFree(info: QuicheRecvInfo)

    fun sendInfoNew(): QuicheSendInfo

    fun sendInfoFree(info: QuicheSendInfo)

    fun sendInfoToAddr(info: QuicheSendInfo): Long

    fun sendInfoToAddrLen(info: QuicheSendInfo): Int

    /**
     * Native pointer to the `from` (local egress) sockaddr quiche filled in after
     * [connSend]. Mirror of [sendInfoToAddr]. Used by the multi-socket driver to
     * route each outgoing datagram to the path socket bound to this local address
     * (slice 3 connection migration). The pointer is into the send_info struct and
     * is valid until the next [connSend] overwrites it.
     */
    fun sendInfoFromAddr(info: QuicheSendInfo): Long

    fun sendInfoFromAddrLen(info: QuicheSendInfo): Int

    /**
     * When quiche's pacer wants the datagram [connSend] just wrote to leave, in nanoseconds on the monotonic clock
     * libquiche reads (the one the loop's clock reads), from the `at` field of the send info. A time at or before
     * now means send at once. Backends read the struct without allocating; the default answers 0, which is never
     * in the future, so a backend without it does not pace. The clock is CLOCK_MONOTONIC on Linux and
     * CLOCK_UPTIME_RAW on Apple platforms and QueryPerformanceCounter nanoseconds on Windows (the patched libquiche
     * converts its instant to each).
     */
    fun sendInfoAtNanos(info: QuicheSendInfo): Long = 0L

    // --- sockaddr decode (slice 3 migration) ---
    // Reverse of SockAddrUtil's encode. The JNI backend forwards to native helpers in
    // quiche_jni.c (native code knows the platform's sockaddr layout — BSD sin_len,
    // AF_INET6 = 10/30/23); FFM and cinterop read the struct directly. Used to turn the
    // raw sockaddr quiche fills (sendInfo.from, path-event addresses) into a [PeerKey].

    /** IP version of the sockaddr at native [addr]: 4 (IPv4), 6 (IPv6), or 0 (unknown). */
    fun sockAddrFamily(addr: Long): Int

    /** UDP port (host byte order) of the sockaddr at [addr]. */
    fun sockAddrPort(addr: Long): Int

    /** IPv4 address bits of the sockaddr at [addr] — opaque identity, valid when family == 4. */
    fun sockAddrV4(addr: Long): Long

    /** High 8 bytes of the IPv6 address at [addr] — opaque identity, valid when family == 6. */
    fun sockAddrV6Hi(addr: Long): Long

    /** Low 8 bytes of the IPv6 address at [addr] — opaque identity, valid when family == 6. */
    fun sockAddrV6Lo(addr: Long): Long

    /**
     * The smoothed RTT of the connection's active path in nanoseconds (`quiche_conn_path_stats`' `rtt`), or
     * [NO_RTT_NANOS] when no path is active. The real backends read it into a per-thread scratch and allocate nothing;
     * this default, for test doubles, reads [connPathStats]. Same threading contract as [connStats].
     */
    fun connActivePathRttNanos(conn: QuicheConn): Long {
        var index = 0L
        while (true) {
            val stats = connPathStats(conn, index++) ?: return NO_RTT_NANOS
            if (stats.active) return stats.rtt.inWholeNanoseconds
        }
    }

    /**
     * The connection's active path as one Long: its index in quiche's path table in the top 16 bits and its
     * `total_pto_count` in the low 48 ([activePathProbesOf]), or [NO_ACTIVE_PATH] when no path is active. The real
     * backends allocate nothing; this default, for test doubles, reads [connPathStats]. Same threading contract as
     * [connStats].
     */
    fun connActivePathProbes(conn: QuicheConn): Long {
        var index = 0L
        while (true) {
            val stats = connPathStats(conn, index) ?: return NO_ACTIVE_PATH
            if (stats.active) return activePathProbesOf(index, stats.totalPtoCount)
            index++
        }
    }

    /** Require a verified certificate on every handshake. Older bindings cannot enforce this and must refuse the bind. */
    fun configRequireClientCert(config: QuicheConfig): Boolean = false

    /**
     * Asks clients for a certificate and only COLLECTS the chain (`quiche_config_collect_client_chain_unjudged`): NO chain is judged, whoever
     * calls this judges it before anything of the client reaches the application. A client that does not hold its leaf's key is still refused, a
     * client without a certificate when [require] says so, and session tickets are off. False when an older binding cannot.
     */
    fun configCollectClientChainUnjudged(
        config: QuicheConfig,
        require: Boolean,
    ): Boolean = false
}

/** What [QuicheApi.connActivePathProbes] answers when no path is active. */
internal const val NO_ACTIVE_PATH = -1L

/** The low 48 bits of [QuicheApi.connActivePathProbes]: the active path's PTO expiries. */
internal const val ACTIVE_PATH_PROBES_MASK = 0xFFFF_FFFF_FFFFL

/** The shift that puts the active path's index in the top 16 bits of [QuicheApi.connActivePathProbes]. */
internal const val ACTIVE_PATH_INDEX_SHIFT = 48

/** [QuicheApi.connActivePathProbes]'s packing of the active path at [index] with [probes] PTO expiries. */
internal fun activePathProbesOf(
    index: Long,
    probes: Long,
): Long = (index shl ACTIVE_PATH_INDEX_SHIFT) or (probes and ACTIVE_PATH_PROBES_MASK)

/** What [QuicheApi.connActivePathRttNanos] answers when the connection has no active path. */
internal const val NO_RTT_NANOS = -1L

/** What [QuicheApi.connTimeoutNanos] answers when quiche has no timer armed. */
internal const val NO_TIMEOUT_NANOS = -1L

/** What [QuicheApi.connDgramMaxWritableBytes] answers when datagrams cannot be sent. */
internal const val NO_DATAGRAM_ROOM = -1

/**
 * Slot width for [QuicheApi.connDrainRetiredScids]'s output buffer: one length byte followed by the
 * connection ID's bytes. Declared once here so the four backends and the driver cannot disagree about
 * the layout they are writing and reading.
 *
 * Public for the same reason [QuicheApi] itself is: the FFM backend lives in the `jvm21` compilation,
 * which `internal` does not reach.
 */

internal const val RETIRED_SCID_SLOT_BYTES = 1 + QUIC_MAX_CONN_ID_LEN

/** What [QuicheApi.connPeerClose] read of the peer's CONNECTION_CLOSE. */
internal sealed interface QuichePeerClose {
    /** The peer has not closed the connection. */
    data object NotClosed : QuichePeerClose

    /** The peer closed with a transport [error] (type 0x1c), blaming [frame], with a reason phrase [reasonLength] bytes long. */
    data class Transport(
        val error: QuicTransportError,
        val frame: QuicCloseFrameType,
        val reasonLength: Int,
    ) : QuichePeerClose

    /** The peer closed with an application [code] (type 0x1d), with a reason phrase [reasonLength] bytes long. */
    data class Application(
        val code: QuicAppErrorCode,
        val reasonLength: Int,
    ) : QuichePeerClose
}

/** The code of the CONNECTION_CLOSE this error is told with, always one a frame can carry: an error with no QUIC code is an INTERNAL_ERROR to the peer. */
internal fun QuicError.closeCode(): Long =
    when (this) {
        is QuicError.PlatformError -> QuicError.InternalError.code
        else -> code
    }

/** The connection handle [QuicheApi.qlogBuiltOut] passes: non-null for the bindings, never read by either qlog answer. */
internal const val PLACEHOLDER_HANDLE = 1L

/** [QuicheApi.connPathAnswers]'s `which` for the number the next 1-RTT packet of the path that carries gets. */
internal const val PATH_NEXT_NUMBER = 0

/** [QuicheApi.connPathAnswers]'s `which` for one past the largest packet that path sent and the peer acknowledged: 0 before the first. */
internal const val PATH_ANSWERED_TO = 1

/** [QuicheApi.connStreamSendCount]'s `which` for the bytes the application wrote. */
internal const val STREAM_COUNT_WRITTEN: Int = 0

/** [QuicheApi.connStreamSendCount]'s `which` for the bytes put in a packet. */
internal const val STREAM_COUNT_SENT: Int = 1

/** [QuicheApi.connStreamSendCount]'s `which` for the bytes the peer acknowledged, as a contiguous prefix. */
internal const val STREAM_COUNT_ACKED: Int = 2

/** [QuicheApi.connStreamSendCount]'s `which` for whether the peer owes an acknowledgement, of data or of our FIN: 1 when it does, else 0. */
internal const val STREAM_COUNT_OWED: Int = 3

/** What [QuicheApi.connStreamSendCount] answers for a stream quiche no longer holds: quiche's `UINT64_MAX`, as a signed -1. */
internal const val NO_STREAM_COUNT: Long = -1L
