@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QUIC_MAX_CONN_ID_LEN
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseFrameType
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.cinterop.quiche.QUICHE_PROTOCOL_VERSION
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_accept
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_clear_virtual_time
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_collect_client_chain_unjudged
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_discover_pmtu
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_enable_dgram
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_enable_early_data
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_enable_hystart
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_enable_pacing
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_free
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_grease
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_load_cert_chain_from_pem_file
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_load_priv_key_from_pem_file
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_load_verify_locations_from_directory
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_load_verify_locations_from_file
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_log_keys
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_new
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_offer_multipath
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_pin_peer_keys
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_require_client_cert
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_active_connection_id_limit
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_application_protos
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_cc_algorithm
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_disable_active_migration
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_congestion_window_packets
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_max_data
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_max_stream_data_bidi_local
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_max_stream_data_bidi_remote
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_max_stream_data_uni
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_max_streams_bidi
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_max_streams_uni
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_initial_rtt
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_connection_window
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_idle_timeout
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_pacing_rate
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_recv_udp_payload_size
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_send_udp_payload_size
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_max_stream_window
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_stateless_reset_token
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_set_ticket_key
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_skip_server_name
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_trust_own_roots
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_use_pem_identity
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_use_pkcs12_identity
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_config_verify_peer
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_abandon_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_active_scids
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_answer_where_asked
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_application_proto
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_available_dcids
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_carry_on_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_close
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_max_writable_len
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_purge_outgoing
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_recv
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_recv_front_len
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_recv_queue_len
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_send
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_dgram_send_queue_len
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_early_data_reason
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_free
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_handshake_pto_ceiling_held
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_initiate_key_update
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_closed
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_draining
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_established
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_handshake_confirmed
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_in_early_data
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_resumed
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_is_timed_out
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_key_updates
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_local_error
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_max_path_id
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_migrate
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_migrate_source
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_new_scid
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_new_scid_on_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_on_timeout
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_open_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_path_answers
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_path_event_next
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_path_state
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_path_stats
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_paths
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_cert
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_cert_chain_at
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_close_frame_type
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_error
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_refusal
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_streams_left_bidi
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_streams_left_uni
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_peer_transport_params
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_probe_now
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_probe_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_probe_path_with
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_qlog_bytes
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_qlog_write_through
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_readable
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_recv
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_recv_gaps
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_recv_room
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_requeue_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_reset_streams_on_early_data_reject
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_retire_dcid
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_retire_path_dcid
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_retired_scid_iter
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_retired_scids
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_scids_left
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_scids_left_on_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_send
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_send_ack_eliciting
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_send_new_token
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_send_on_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_session
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_handshake_pto_ceiling
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_keylog_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_path_backup
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_peer_address_validated
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_qlog_path
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_session
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_set_token
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_skipped_numbers
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_socket_own_ids
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_source_id
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_source_ids
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stats
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_capacity
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_data_unacknowledged
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_priority
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_recv
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_send
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_send_count
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_shutdown
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_stream_writable_next
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_take_new_token
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_timeout_as_nanos
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_trace_id
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_writable
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_connect
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_connection_id_iter_free
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_connection_id_iter_next
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_header_info
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_negotiate_version
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_closed
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_failed_validation
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_free
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_new
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_peer_migrated
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_pmtu_updated
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_type
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_event_validated
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_path_stats
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_pin_monotonic_time_nanos
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_qlog_sync
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_recv_info
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_refuse
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_retry
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_send_info
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_set_virtual_time_nanos
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_stats
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_stream_iter_free
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_stream_iter_next
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_transport_params
import com.ditchoom.quic.read
import com.ditchoom.udp.SockAddrWire
import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.rawValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.memcpy
import platform.posix.memset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Kotlin/Native [QuicheApi] implementation (Apple and Linux) backed by the `Quiche` cinterop.
 *
 * Converts between [Long]-based handles and [kotlinx.cinterop.CPointer] types.
 * The only platform-specific read is the sockaddr family byte layout.
 * All `memScoped` blocks use stack allocation — fast, no GC pressure.
 */
internal object CinteropQuicheApi : QuicheApi, QuicheClockPin, QuicheVirtualClock {
    init {
        QuicheClockPins.bind(this, this)
        QuicheVirtualClocks.loaded(this)
    }

    // --- Config ---

    override fun configNew(version: Int): QuicheConfig =
        QuicheConfig(quiche_config_new(QUICHE_PROTOCOL_VERSION.convert())!!.rawValue.toLong())

    override fun configFree(config: QuicheConfig) = quiche_config_free(config.handle.toCPointer()!!)

    override fun configSetApplicationProtos(
        config: QuicheConfig,
        protosAddr: Long,
        protosLen: Int,
    ): Int = quiche_config_set_application_protos(config.handle.toCPointer()!!, protosAddr.toCPointer()!!, protosLen.convert())

    override fun configSetMaxIdleTimeout(
        config: QuicheConfig,
        timeout: Long,
    ) = quiche_config_set_max_idle_timeout(config.handle.toCPointer()!!, timeout.convert())

    override fun configSetMaxRecvUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    ) = quiche_config_set_max_recv_udp_payload_size(config.handle.toCPointer()!!, size.convert())

    override fun configSetMaxSendUdpPayloadSize(
        config: QuicheConfig,
        size: Long,
    ) = quiche_config_set_max_send_udp_payload_size(config.handle.toCPointer()!!, size.convert())

    override fun configSetInitialMaxData(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_initial_max_data(config.handle.toCPointer()!!, v.convert())

    override fun configSetInitialMaxStreamDataBidiLocal(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_initial_max_stream_data_bidi_local(config.handle.toCPointer()!!, v.convert())

    override fun configSetInitialMaxStreamDataBidiRemote(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_initial_max_stream_data_bidi_remote(config.handle.toCPointer()!!, v.convert())

    override fun configSetInitialMaxStreamDataUni(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_initial_max_stream_data_uni(config.handle.toCPointer()!!, v.convert())

    override fun configSetInitialMaxStreamsBidi(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_initial_max_streams_bidi(config.handle.toCPointer()!!, v.convert())

    override fun configSetInitialMaxStreamsUni(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_initial_max_streams_uni(config.handle.toCPointer()!!, v.convert())

    override fun configSetDisableActiveMigration(
        config: QuicheConfig,
        v: Boolean,
    ) = quiche_config_set_disable_active_migration(config.handle.toCPointer()!!, v)

    override fun configSetActiveConnectionIdLimit(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_active_connection_id_limit(config.handle.toCPointer()!!, v.convert())

    override fun configVerifyPeer(
        config: QuicheConfig,
        v: Boolean,
    ) = quiche_config_verify_peer(config.handle.toCPointer()!!, v)

    override fun configTrustOwnRoots(
        config: QuicheConfig,
        pemAddr: Long,
        pemLen: Int,
    ): Int = quiche_config_trust_own_roots(config.handle.toCPointer()!!, pemAddr.toCPointer(), pemLen.convert())

    override fun configPinPeerKeys(
        config: QuicheConfig,
        hashesAddr: Long,
        count: Int,
        ownCertificateAlone: Boolean,
    ): Boolean = quiche_config_pin_peer_keys(config.handle.toCPointer()!!, hashesAddr.toCPointer(), count.convert(), ownCertificateAlone)

    override fun configSkipServerName(config: QuicheConfig) = quiche_config_skip_server_name(config.handle.toCPointer()!!)

    override fun configRequireClientCert(config: QuicheConfig): Boolean = quiche_config_require_client_cert(config.handle.toCPointer()!!)

    override fun configCollectClientChainUnjudged(
        config: QuicheConfig,
        require: Boolean,
    ): Boolean = quiche_config_collect_client_chain_unjudged(config.handle.toCPointer()!!, require)

    override fun configEnablePacing(
        config: QuicheConfig,
        v: Boolean,
    ) = quiche_config_enable_pacing(config.handle.toCPointer()!!, v)

    override fun configSetMaxPacingRate(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_max_pacing_rate(config.handle.toCPointer()!!, v.convert())

    override fun configSetCcAlgorithm(
        config: QuicheConfig,
        algo: Int,
    ) = quiche_config_set_cc_algorithm(config.handle.toCPointer()!!, algo.convert())

    override fun configEnableHystart(
        config: QuicheConfig,
        v: Boolean,
    ) = quiche_config_enable_hystart(config.handle.toCPointer()!!, v)

    override fun configSetInitialCongestionWindowPackets(
        config: QuicheConfig,
        packets: Long,
    ) = quiche_config_set_initial_congestion_window_packets(config.handle.toCPointer()!!, packets.convert())

    override fun configSetMaxConnectionWindow(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_max_connection_window(config.handle.toCPointer()!!, v.convert())

    override fun configSetMaxStreamWindow(
        config: QuicheConfig,
        v: Long,
    ) = quiche_config_set_max_stream_window(config.handle.toCPointer()!!, v.convert())

    override fun configDiscoverPmtu(
        config: QuicheConfig,
        v: Boolean,
    ) = quiche_config_discover_pmtu(config.handle.toCPointer()!!, v)

    override fun configEnableEarlyData(config: QuicheConfig) = quiche_config_enable_early_data(config.handle.toCPointer()!!)

    override fun configSetTicketKey(
        config: QuicheConfig,
        keyAddr: Long,
        keyLen: Int,
    ): Int = quiche_config_set_ticket_key(config.handle.toCPointer()!!, keyAddr.toCPointer()!!, keyLen.convert())

    override fun configSetStatelessResetToken(
        config: QuicheConfig,
        tokenAddr: Long,
    ) = quiche_config_set_stateless_reset_token(config.handle.toCPointer()!!, tokenAddr.toCPointer()!!)

    override fun configGrease(
        config: QuicheConfig,
        v: Boolean,
    ) = quiche_config_grease(config.handle.toCPointer()!!, v)

    override fun configEnableDgram(
        config: QuicheConfig,
        enabled: Boolean,
        recvQueueLen: Long,
        sendQueueLen: Long,
    ) = quiche_config_enable_dgram(config.handle.toCPointer()!!, enabled, recvQueueLen.convert(), sendQueueLen.convert())

    // --- Connection ---

    override fun connect(
        serverNameAddr: Long,
        serverNameLen: Int,
        scidAddr: Long,
        scidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ): QuicheConn {
        val conn =
            quiche_connect(
                serverNameAddr.toCPointer<ByteVar>()?.toKString(),
                scidAddr.toCPointer<UByteVar>()!!,
                scidLen.convert(),
                localAddr.toCPointer()!!,
                localAddrLen.convert(),
                peerAddr.toCPointer()!!,
                peerAddrLen.convert(),
                config.handle.toCPointer()!!,
            ) ?: error("quiche_connect returned null")
        return QuicheConn(conn.rawValue.toLong())
    }

    override fun connFree(conn: QuicheConn) = quiche_conn_free(conn.handle.toCPointer()!!)

    override fun connRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        recvInfo: QuicheRecvInfo,
    ): Int =
        quiche_conn_recv(
            conn.handle.toCPointer()!!,
            buf.toCPointer<ByteVar>()!!.reinterpret(),
            bufLen.convert(),
            recvInfo.handle.toCPointer()!!,
        ).toInt()

    override fun connSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int =
        quiche_conn_send(
            conn.handle.toCPointer()!!,
            buf.toCPointer<ByteVar>()!!.reinterpret(),
            bufLen.convert(),
            sendInfo.handle.toCPointer()!!,
        ).toInt()

    override fun connSendFrom(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
        fromAddr: Long,
        fromLen: Int,
        sendInfo: QuicheSendInfo,
    ): Int =
        quiche_conn_send_on_path(
            conn.handle.toCPointer()!!,
            buf.toCPointer<ByteVar>()!!.reinterpret(),
            bufLen.convert(),
            fromAddr.toCPointer()!!,
            fromLen.convert(),
            // To any address of the peer's.
            null,
            0.convert(),
            sendInfo.handle.toCPointer()!!,
        ).toInt()

    override fun connStreamRecv(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult {
        memScoped {
            val fin = alloc<BooleanVar>()
            val errorCode = alloc<ULongVar>()
            val result =
                quiche_conn_stream_recv(
                    conn.handle.toCPointer()!!,
                    streamId.id.convert(),
                    buf.toCPointer<UByteVar>()!!,
                    bufLen.convert(),
                    fin.ptr,
                    errorCode.ptr,
                )
            return when {
                result > 0 -> StreamRecvResult.Data(result.toInt(), fin.value)
                result == 0L -> StreamRecvResult.Data(0, fin.value)
                result.toInt() == QUICHE_ERR_DONE -> StreamRecvResult.Done
                result.toInt() == QUICHE_ERR_STREAM_RESET -> StreamRecvResult.Reset(QuicAppErrorCode(errorCode.value.toLong()))
                else -> StreamRecvResult.Error(result.toInt())
            }
        }
    }

    override fun connStreamSend(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendResult {
        memScoped {
            val errorCode = alloc<ULongVar>()
            val result =
                quiche_conn_stream_send(
                    conn.handle.toCPointer()!!,
                    streamId.id.convert(),
                    if (bufLen > 0) buf.toCPointer<UByteVar>() else null,
                    bufLen.convert(),
                    fin,
                    errorCode.ptr,
                ).toInt()
            // quiche fills out_error_code only on STREAM_STOPPED / STREAM_RESET.
            val peerCode =
                if (result == QUICHE_ERR_STREAM_STOPPED || result == QUICHE_ERR_STREAM_RESET) {
                    QuicAppErrorCode(errorCode.value.toLong())
                } else {
                    null
                }
            return StreamSendResult(result, peerCode)
        }
    }

    override fun connStreamSendStep(
        conn: QuicheConn,
        streamId: QuicStreamId,
        buf: Long,
        bufLen: Int,
        fin: Boolean,
    ): StreamSendStep =
        memScoped {
            val errorCode = alloc<ULongVar>()
            val result =
                quiche_conn_stream_send(
                    conn.handle.toCPointer()!!,
                    streamId.id.convert(),
                    if (bufLen > 0) buf.toCPointer<UByteVar>() else null,
                    bufLen.convert(),
                    fin,
                    errorCode.ptr,
                ).toInt()
            // quiche fills out_error_code only on STREAM_STOPPED / STREAM_RESET, and it is read only then.
            StreamSendStep.of(result) { QuicAppErrorCode(errorCode.value.toLong()) }
        }

    override fun connStreamCapacity(
        conn: QuicheConn,
        streamId: QuicStreamId,
    ): Long = quiche_conn_stream_capacity(conn.handle.toCPointer()!!, streamId.id.convert()).convert()

    override fun connPeerStreamsLeftBidi(conn: QuicheConn): Long = quiche_conn_peer_streams_left_bidi(conn.handle.toCPointer()!!).convert()

    override fun connPeerStreamsLeftUni(conn: QuicheConn): Long = quiche_conn_peer_streams_left_uni(conn.handle.toCPointer()!!).convert()

    override fun connStreamShutdown(
        conn: QuicheConn,
        streamId: QuicStreamId,
        direction: Int,
        err: Long,
    ): Int =
        // The `enum quiche_shutdown` param accepts its integer value via convert(), exactly like
        // configSetCcAlgorithm's enum arg (0 = QUICHE_SHUTDOWN_READ, 1 = QUICHE_SHUTDOWN_WRITE).
        quiche_conn_stream_shutdown(
            conn.handle.toCPointer()!!,
            streamId.id.convert(),
            direction.convert(),
            err.convert(),
        )

    override fun connStreamPriority(
        conn: QuicheConn,
        streamId: QuicStreamId,
        urgency: Int,
        incremental: Boolean,
    ): Int = quiche_conn_stream_priority(conn.handle.toCPointer()!!, streamId.id.convert(), urgency.convert(), incremental)

    override fun connPeerCert(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int =
        memScoped {
            val out = alloc<CPointerVar<UByteVar>>() // const uint8_t **out
            val outLen = alloc<ULongVar>() // size_t *out_len
            quiche_conn_peer_cert(conn.handle.toCPointer()!!, out.ptr, outLen.ptr)
            val len = outLen.value.toInt()
            val src = out.value
            if (len <= 0 || src == null) {
                0
            } else {
                // Copy out only when it fits; otherwise report the needed length so the caller retries.
                if (len <= bufLen) {
                    memcpy(buf.toCPointer<UByteVar>()!!, src, len.convert())
                }
                len
            }
        }

    override fun connPeerRefusal(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = quiche_conn_peer_refusal(conn.handle.toCPointer()!!, buf.toCPointer(), bufLen.convert()).toInt()

    override fun connPeerCertChainAt(
        conn: QuicheConn,
        index: Int,
        buf: Long,
        bufLen: Int,
    ): Int {
        if (index < 0) return 0
        return memScoped {
            val out = alloc<CPointerVar<UByteVar>>() // const uint8_t **out
            val outLen = alloc<ULongVar>() // size_t *out_len
            quiche_conn_peer_cert_chain_at(conn.handle.toCPointer()!!, index.convert(), out.ptr, outLen.ptr)
            val len = outLen.value.toInt()
            val src = out.value
            if (len <= 0 || src == null) {
                0
            } else {
                // Same snprintf-style contract as connPeerCert: copy only when it fits.
                if (len <= bufLen) {
                    memcpy(buf.toCPointer<UByteVar>()!!, src, len.convert())
                }
                len
            }
        }
    }

    override fun connApplicationProto(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int =
        memScoped {
            val out = alloc<CPointerVar<UByteVar>>() // const uint8_t **out
            val outLen = alloc<ULongVar>() // size_t *out_len
            quiche_conn_application_proto(conn.handle.toCPointer()!!, out.ptr, outLen.ptr)
            val len = outLen.value.toInt()
            val src = out.value
            if (len <= 0 || src == null) {
                0
            } else {
                // Same snprintf-style contract as connPeerCert: copy only when it fits.
                if (len <= bufLen) {
                    memcpy(buf.toCPointer<UByteVar>()!!, src, len.convert())
                }
                len
            }
        }

    override fun connTraceId(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int =
        copyConnBytes(buf, bufLen) { out, outLen ->
            quiche_conn_trace_id(conn.handle.toCPointer()!!, out, outLen)
        }

    override fun connSourceId(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int =
        copyConnBytes(buf, bufLen) { out, outLen ->
            quiche_conn_source_id(conn.handle.toCPointer()!!, out, outLen)
        }

    /**
     * Shared body for quiche's `(const uint8_t **out, size_t *out_len)` readers, honouring the
     * snprintf-style contract: copy only when it fits, always return the true length. Factored out
     * because [connTraceId] and [connSourceId] differ solely in which C function they call.
     */
    private inline fun copyConnBytes(
        buf: Long,
        bufLen: Int,
        read: (CPointer<CPointerVar<UByteVar>>, CPointer<ULongVar>) -> Unit,
    ): Int =
        memScoped {
            val out = alloc<CPointerVar<UByteVar>>()
            val outLen = alloc<ULongVar>()
            read(out.ptr, outLen.ptr)
            val len = outLen.value.toInt()
            val src = out.value
            if (len <= 0 || src == null) {
                0
            } else {
                if (len <= bufLen) {
                    memcpy(buf.toCPointer<UByteVar>()!!, src, len.convert())
                }
                len
            }
        }

    override fun connPeerError(conn: QuicheConn): QuicError? = readConnError(conn, peer = true)

    override fun connLocalError(conn: QuicheConn): QuicError? = readConnError(conn, peer = false)

    override fun connPeerClose(
        conn: QuicheConn,
        reasonOut: Long,
        reasonCapacity: Int,
    ): QuichePeerClose =
        memScoped {
            val isApp = alloc<BooleanVar>()
            val code = alloc<ULongVar>()
            val reason = alloc<CPointerVar<UByteVar>>()
            val reasonLen = alloc<ULongVar>()
            val present = quiche_conn_peer_error(conn.handle.toCPointer()!!, isApp.ptr, code.ptr, reason.ptr, reasonLen.ptr)
            if (!present) return@memScoped QuichePeerClose.NotClosed
            val length = reasonLen.value.toInt()
            val copied = minOf(length, reasonCapacity)
            val src = reason.value
            if (copied > 0 && src != null) memcpy(reasonOut.toCPointer<UByteVar>()!!, src, copied.convert())
            if (isApp.value) return@memScoped QuichePeerClose.Application(QuicAppErrorCode(code.value.toLong()), length)
            val frameType = alloc<ULongVar>()
            val named = quiche_conn_peer_close_frame_type(conn.handle.toCPointer()!!, frameType.ptr)
            val type = frameType.value.toLong()
            val frame = if (named && type != 0L) QuicCloseFrameType.Named(type) else QuicCloseFrameType.NotNamed
            QuichePeerClose.Transport(QuicError.fromTransportCode(code.value.toLong()), frame, length)
        }

    /**
     * Shared decode for `quiche_conn_{peer,local}_error`: the typed [QuicError] when the C call reports a
     * close, else null. `is_app` selects the application vs transport mapping; the peer's reason phrase is
     * read by [connPeerClose].
     */
    private fun readConnError(
        conn: QuicheConn,
        peer: Boolean,
    ): QuicError? =
        memScoped {
            val isApp = alloc<BooleanVar>()
            val code = alloc<ULongVar>()
            val reason = alloc<CPointerVar<UByteVar>>()
            val reasonLen = alloc<ULongVar>()
            val present =
                if (peer) {
                    quiche_conn_peer_error(conn.handle.toCPointer()!!, isApp.ptr, code.ptr, reason.ptr, reasonLen.ptr)
                } else {
                    quiche_conn_local_error(conn.handle.toCPointer()!!, isApp.ptr, code.ptr, reason.ptr, reasonLen.ptr)
                }
            if (!present) {
                null
            } else if (isApp.value) {
                QuicError.ApplicationError(code.value.toLong())
            } else {
                QuicError.fromTransportCode(code.value.toLong())
            }
        }

    // --- Stats (RFC_DETERMINISTIC_SIMULATION.md §5.1 item 5) ---

    /**
     * [QuicheApi.connLossEvidence] reads two fields of the stats struct and builds no [QuicConnStats]: the
     * struct is a `memScoped` out-parameter, native memory like the ones of [connStreamRecv] and
     * [connStreamSend], so a call allocates nothing on the Kotlin heap beyond what those do.
     */
    override fun connLossEvidence(conn: QuicheConn): Long =
        memScoped {
            val out = alloc<quiche_stats>()
            quiche_conn_stats(conn.handle.toCPointer()!!, out.ptr)
            out.lost.toLong() + out.retrans.toLong()
        }

    /** As [connLossEvidence]: one field of the struct, nothing on the Kotlin heap. */
    override fun connAckedBytes(conn: QuicheConn): Long =
        memScoped {
            val out = alloc<quiche_stats>()
            quiche_conn_stats(conn.handle.toCPointer()!!, out.ptr)
            out.acked_bytes.toLong()
        }

    override fun connStats(conn: QuicheConn): QuicConnStats? =
        memScoped {
            val out = alloc<quiche_stats>()
            quiche_conn_stats(conn.handle.toCPointer()!!, out.ptr)
            QuicConnStats(
                recv = out.recv.toLong(),
                sent = out.sent.toLong(),
                lost = out.lost.toLong(),
                spuriousLost = out.spurious_lost.toLong(),
                retrans = out.retrans.toLong(),
                sentBytes = out.sent_bytes.toLong(),
                recvBytes = out.recv_bytes.toLong(),
                ackedBytes = out.acked_bytes.toLong(),
                lostBytes = out.lost_bytes.toLong(),
                streamRetransBytes = out.stream_retrans_bytes.toLong(),
                dgramRecv = out.dgram_recv.toLong(),
                dgramSent = out.dgram_sent.toLong(),
                pathsCount = out.paths_count.toLong(),
            )
        }

    /**
     * `quiche_conn_peer_transport_params` returns false until the handshake has processed the peer's
     * parameters — [PeerTransportParams.NotYetNegotiated], a timing state that resolves on its own.
     *
     * The out-struct is **zeroed before the call**: `memScoped { alloc<T>() }` hands back uninitialised
     * stack, and while quiche writes every field on the `true` path, nothing in the type system says so.
     * One refactor that reads a field on the `false` path would otherwise be reading stack garbage, and
     * an ABI-sensitive struct is the last place to leave that latent.
     */
    override fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams =
        memScoped {
            val out = alloc<quiche_transport_params>()
            memset(out.ptr, 0, sizeOf<quiche_transport_params>().convert())
            if (!quiche_conn_peer_transport_params(conn.handle.toCPointer()!!, out.ptr)) {
                return@memScoped PeerTransportParams.NotYetNegotiated
            }
            PeerTransportParams.Negotiated(
                maxIdleTimeoutMillis = out.peer_max_idle_timeout.toLong(),
                maxUdpPayloadSize = out.peer_max_udp_payload_size.toLong(),
                initialMaxData = out.peer_initial_max_data.toLong(),
                initialMaxStreamDataBidiLocal = out.peer_initial_max_stream_data_bidi_local.toLong(),
                initialMaxStreamDataBidiRemote = out.peer_initial_max_stream_data_bidi_remote.toLong(),
                initialMaxStreamDataUni = out.peer_initial_max_stream_data_uni.toLong(),
                initialMaxStreamsBidi = out.peer_initial_max_streams_bidi.toLong(),
                initialMaxStreamsUni = out.peer_initial_max_streams_uni.toLong(),
                ackDelayExponent = out.peer_ack_delay_exponent.toLong(),
                maxAckDelayMillis = out.peer_max_ack_delay.toLong(),
                disableActiveMigration = out.peer_disable_active_migration,
                activeConnIdLimit = out.peer_active_conn_id_limit.toLong(),
                maxDatagramFrameSize = out.peer_max_datagram_frame_size.toLong(),
            )
        }

    override fun connPathStats(
        conn: QuicheConn,
        pathIdx: Long,
    ): QuicPathStats? =
        memScoped {
            val out = alloc<quiche_path_stats>()
            val rc = quiche_conn_path_stats(conn.handle.toCPointer()!!, pathIdx.convert(), out.ptr)
            if (rc < 0) return@memScoped null
            QuicPathStats(
                local =
                    decodePeerKey(
                        out.local_addr.ptr.rawValue
                            .toLong(),
                    ),
                remote =
                    decodePeerKey(
                        out.peer_addr.ptr.rawValue
                            .toLong(),
                    ),
                validationState = out.validation_state.toLong(),
                active = out.active,
                recv = out.recv.toLong(),
                sent = out.sent.toLong(),
                lost = out.lost.toLong(),
                retrans = out.retrans.toLong(),
                totalPtoCount = out.total_pto_count.toLong(),
                rtt = out.rtt.toLong().nanoseconds,
                minRtt = out.min_rtt.toLong().nanoseconds,
                maxRtt = out.max_rtt.toLong().nanoseconds,
                rttvar = out.rttvar.toLong().nanoseconds,
                cwnd = out.cwnd.toLong(),
                sentBytes = out.sent_bytes.toLong(),
                recvBytes = out.recv_bytes.toLong(),
                lostBytes = out.lost_bytes.toLong(),
                streamRetransBytes = out.stream_retrans_bytes.toLong(),
                pmtu = out.pmtu.toLong(),
                deliveryRate = out.delivery_rate.toLong(),
            )
        }

    // --- Unreliable datagrams (RFC 9221) ---

    override fun connDgramSend(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int =
        quiche_conn_dgram_send(
            conn.handle.toCPointer()!!,
            if (bufLen > 0) buf.toCPointer<UByteVar>() else null,
            bufLen.convert(),
        ).toInt()

    override fun connDgramRecv(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvResult {
        // ssize_t: >= 0 length (datagrams have no FIN), QUICHE_ERR_DONE when none queued, else error.
        val result =
            quiche_conn_dgram_recv(
                conn.handle.toCPointer()!!,
                buf.toCPointer<UByteVar>()!!,
                bufLen.convert(),
            )
        return when {
            result >= 0 -> StreamRecvResult.Data(result.toInt(), false)
            result.toInt() == QUICHE_ERR_DONE -> StreamRecvResult.Done
            else -> StreamRecvResult.Error(result.toInt())
        }
    }

    override fun connDgramRecvStep(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): StreamRecvStep {
        val result = quiche_conn_dgram_recv(conn.handle.toCPointer()!!, buf.toCPointer<UByteVar>()!!, bufLen.convert())
        return if (result >= 0) StreamRecvStep.data(result.toInt(), false) else StreamRecvStep.error(result.toInt())
    }

    override fun connDgramMaxWritableBytes(conn: QuicheConn): Int {
        val raw = quiche_conn_dgram_max_writable_len(conn.handle.toCPointer()!!)
        return if (raw < 0) NO_DATAGRAM_ROOM else raw.toInt()
    }

    override fun connDgramPurgeOutgoing(conn: QuicheConn): Int {
        val held = quiche_conn_dgram_send_queue_len(conn.handle.toCPointer()!!)
        quiche_conn_dgram_purge_outgoing(conn.handle.toCPointer()!!, staticCFunction { _, _ -> true })
        return held.toInt()
    }

    override fun connDgramSendQueueLen(conn: QuicheConn): Int = quiche_conn_dgram_send_queue_len(conn.handle.toCPointer()!!).toInt()

    override fun connDgramRecvQueueLen(conn: QuicheConn): Int = quiche_conn_dgram_recv_queue_len(conn.handle.toCPointer()!!).toInt()

    override fun hasReadableDgram(conn: QuicheConn): Boolean = quiche_conn_dgram_recv_front_len(conn.handle.toCPointer()!!) >= 0

    override fun connIsEstablished(conn: QuicheConn): Boolean = quiche_conn_is_established(conn.handle.toCPointer()!!)

    override fun connIsHandshakeConfirmed(conn: QuicheConn): Boolean = quiche_conn_is_handshake_confirmed(conn.handle.toCPointer()!!)

    override fun connInitiateKeyUpdate(conn: QuicheConn): Boolean = quiche_conn_initiate_key_update(conn.handle.toCPointer()!!)

    override fun connKeyUpdates(conn: QuicheConn): Long = quiche_conn_key_updates(conn.handle.toCPointer()!!).toLong()

    override fun connIsClosed(conn: QuicheConn): Boolean = quiche_conn_is_closed(conn.handle.toCPointer()!!)

    override fun connIsDraining(conn: QuicheConn): Boolean = quiche_conn_is_draining(conn.handle.toCPointer()!!)

    override fun connIsTimedOut(conn: QuicheConn): Boolean = quiche_conn_is_timed_out(conn.handle.toCPointer()!!)

    override fun connSetSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = quiche_conn_set_session(conn.handle.toCPointer()!!, buf.toCPointer()!!, bufLen.convert())

    override fun connSetToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = quiche_conn_set_token(conn.handle.toCPointer()!!, buf.toCPointer()!!, bufLen.convert())

    override fun connTakeNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = quiche_conn_take_new_token(conn.handle.toCPointer()!!, buf.toCPointer()!!, bufLen.convert()).toInt()

    override fun connSendNewToken(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int = quiche_conn_send_new_token(conn.handle.toCPointer()!!, buf.toCPointer()!!, bufLen.convert())

    override fun connSetPeerAddressValidated(conn: QuicheConn): Int = quiche_conn_set_peer_address_validated(conn.handle.toCPointer()!!)

    override fun connSession(
        conn: QuicheConn,
        buf: Long,
        bufLen: Int,
    ): Int =
        copyConnBytes(buf, bufLen) { out, outLen ->
            quiche_conn_session(conn.handle.toCPointer()!!, out, outLen)
        }

    override fun connIsResumed(conn: QuicheConn): Boolean = quiche_conn_is_resumed(conn.handle.toCPointer()!!)

    override fun connIsInEarlyData(conn: QuicheConn): Boolean = quiche_conn_is_in_early_data(conn.handle.toCPointer()!!)

    override fun connEarlyDataReason(conn: QuicheConn): Int = quiche_conn_early_data_reason(conn.handle.toCPointer()!!).toInt()

    override fun connResetStreamsOnEarlyDataReject(conn: QuicheConn) =
        quiche_conn_reset_streams_on_early_data_reject(conn.handle.toCPointer()!!)

    override fun connStreamDataUnacknowledged(conn: QuicheConn): Boolean =
        quiche_conn_stream_data_unacknowledged(conn.handle.toCPointer()!!)

    override fun connStreamSendCount(
        conn: QuicheConn,
        stream: Long,
        which: Int,
    ): Long = quiche_conn_stream_send_count(conn.handle.toCPointer()!!, stream.toULong(), which.toUInt()).toLong()

    override fun connRecvGaps(conn: QuicheConn): Long = quiche_conn_recv_gaps(conn.handle.toCPointer()!!).toLong()

    override fun connSkippedNumbers(conn: QuicheConn): Long = quiche_conn_skipped_numbers(conn.handle.toCPointer()!!).toLong()

    override fun connRecvRoom(conn: QuicheConn): Long = quiche_conn_recv_room(conn.handle.toCPointer()!!).toLong()

    override fun connTimeout(conn: QuicheConn): Duration? {
        val nanos = quiche_conn_timeout_as_nanos(conn.handle.toCPointer()!!)
        return if (nanos == ULong.MAX_VALUE) null else nanos.toLong().nanoseconds
    }

    override fun connTimeoutNanos(conn: QuicheConn): Long {
        val nanos = quiche_conn_timeout_as_nanos(conn.handle.toCPointer()!!)
        return if (nanos == ULong.MAX_VALUE) NO_TIMEOUT_NANOS else nanos.toLong()
    }

    override fun connOnTimeout(conn: QuicheConn) = quiche_conn_on_timeout(conn.handle.toCPointer()!!)

    // Caller-clock (RFC §6.1): thread-local virtual clock in the patched libquiche. Simulation-only.
    override fun setThreadVirtualTimeNanos(nanos: Long) = quiche_set_virtual_time_nanos(nanos.convert())

    override fun clearThreadVirtualTime() = quiche_clear_virtual_time()

    // Monotonic pin: production; the loop's one clock read per pass becomes libquiche's clock on this thread.
    override fun pinMonotonic(nanos: Long): PinAnswer =
        if (quiche_pin_monotonic_time_nanos(nanos.convert()) == PINNED) PinAnswer.Pinned else PinAnswer.Unsupported

    override fun unpin() = quiche_clear_virtual_time()

    override fun connSendAckEliciting(conn: QuicheConn): Int = quiche_conn_send_ack_eliciting(conn.handle.toCPointer()!!).toInt()

    override fun connProbeNow(conn: QuicheConn): Int = quiche_conn_probe_now(conn.handle.toCPointer()!!).toInt()

    override fun connPathAnswers(
        conn: QuicheConn,
        which: Int,
    ): Long = quiche_conn_path_answers(conn.handle.toCPointer()!!, which.toUInt()).toLong()

    override fun connRequeuePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int =
        quiche_conn_requeue_path(
            conn.handle.toCPointer()!!,
            localAddr.toCPointer()!!,
            localLen.convert(),
            peerAddr.toCPointer()!!,
            peerLen.convert(),
        ).toInt()

    override fun connPathState(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int =
        quiche_conn_path_state(
            conn.handle.toCPointer()!!,
            localAddr.toCPointer()!!,
            localLen.convert(),
            peerAddr.toCPointer()!!,
            peerLen.convert(),
        )

    override fun connRetirePathDcid(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): Int =
        quiche_conn_retire_path_dcid(
            conn.handle.toCPointer()!!,
            localAddr.toCPointer()!!,
            localLen.convert(),
            peerAddr.toCPointer()!!,
            peerLen.convert(),
        )

    override fun configSetInitialRtt(
        config: QuicheConfig,
        nanos: Long,
    ) = quiche_config_set_initial_rtt(config.handle.toCPointer()!!, nanos.convert())

    override fun connSetHandshakePtoCeiling(
        conn: QuicheConn,
        ceiling: PtoCeiling,
    ) = quiche_conn_set_handshake_pto_ceiling(
        conn.handle.toCPointer()!!,
        ptoCeilingFirstNanos(ceiling).convert(),
        ptoCeilingGrowth(ceiling).convert(),
        ptoCeilingMaxNanos(ceiling).convert(),
    )

    override fun connHandshakePtoCeilingHeld(conn: QuicheConn): Boolean = quiche_conn_handshake_pto_ceiling_held(conn.handle.toCPointer()!!)

    override fun connClose(
        conn: QuicheConn,
        error: QuicError,
        reasonAddr: Long,
        reasonLen: Int,
    ): Int =
        quiche_conn_close(
            conn.handle.toCPointer()!!,
            error is QuicError.ApplicationError,
            error.closeCode().convert(),
            reasonAddr.toCPointer(),
            reasonLen.convert(),
        ).toInt()

    override fun connSetQlogPath(
        conn: QuicheConn,
        path: String,
        title: String,
        desc: String,
    ): Boolean =
        // cinterop maps quiche's `const char *` params to Kotlin `String?` (auto-converting the
        // Kotlin String to a NUL-terminated C string), so pass the Strings straight through — no
        // manual `.cstr`/memScoped marshaling.
        quiche_conn_set_qlog_path(conn.handle.toCPointer()!!, path, title, desc)

    override fun connQlogBytes(conn: QuicheConn): Long = quiche_conn_qlog_bytes(conn.handle.toCPointer()!!).toLong()

    override fun connQlogWriteThrough(conn: QuicheConn) = quiche_conn_qlog_write_through(conn.handle.toCPointer()!!)

    override fun qlogSync(): Boolean = quiche_qlog_sync()

    override fun configLogKeys(config: QuicheConfig) = quiche_config_log_keys(config.handle.toCPointer()!!)

    override fun connSetKeylogPath(
        conn: QuicheConn,
        path: String,
    ): Boolean = quiche_conn_set_keylog_path(conn.handle.toCPointer()!!, path)

    // --- Path migration ---

    override fun configOfferMultipath(
        config: QuicheConfig,
        largest: MultipathId,
    ): Int = quiche_config_offer_multipath(config.handle.toCPointer()!!, largest.value.toUInt())

    override fun connMaxPathId(conn: QuicheConn): PathIdLimit = PathIdLimit(quiche_conn_max_path_id(conn.handle.toCPointer()!!))

    override fun connScidsLeftOnPath(
        conn: QuicheConn,
        path: MultipathId,
    ): Long = quiche_conn_scids_left_on_path(conn.handle.toCPointer()!!, path.value.toUInt()).toLong()

    override fun connNewScidOnPath(
        conn: QuicheConn,
        path: MultipathId,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
    ): QuicheNumber =
        QuicheNumber(
            quiche_conn_new_scid_on_path(
                conn.handle.toCPointer()!!,
                path.value.toUInt(),
                scidAddr.toCPointer()!!,
                scidLen.convert(),
                resetTokenAddr.toCPointer()!!,
            ),
        )

    override fun connOpenPath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): PathOpening =
        PathOpening(
            quiche_conn_open_path(
                conn.handle.toCPointer()!!,
                localAddr.toCPointer()!!,
                localLen.convert(),
                peerAddr.toCPointer()!!,
                peerLen.convert(),
                initialRttNanos.toULong(),
            ),
        )

    override fun connCarryOnPath(
        conn: QuicheConn,
        order: CarryOrder,
    ): Int = quiche_conn_carry_on_path(conn.handle.toCPointer()!!, order.raw)

    override fun connAbandonPath(
        conn: QuicheConn,
        path: MultipathId,
        errorCode: Long,
    ): Int = quiche_conn_abandon_path(conn.handle.toCPointer()!!, path.value.toUInt(), errorCode.toULong())

    override fun connSetPathWish(
        conn: QuicheConn,
        path: MultipathId,
        wish: PathWish,
    ): Int = quiche_conn_set_path_backup(conn.handle.toCPointer()!!, path.value.toUInt(), wish == PathWish.Backup)

    override fun connAnswerWhereAsked(conn: QuicheConn): Int = quiche_conn_answer_where_asked(conn.handle.toCPointer()!!)

    override fun connPaths(
        conn: QuicheConn,
        out: Long,
        maxPaths: Int,
    ): Int = quiche_conn_paths(conn.handle.toCPointer()!!, out.toCPointer(), maxPaths.convert()).toInt()

    override fun connProbePath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): ProbeOutcome =
        memScoped {
            val seqOut = alloc<ULongVar>()
            val rc =
                quiche_conn_probe_path(
                    conn.handle.toCPointer()!!,
                    localAddr.toCPointer()!!,
                    localLen.convert(),
                    peerAddr.toCPointer()!!,
                    peerLen.convert(),
                    seqOut.ptr,
                )
            if (rc >= 0) ProbeOutcome.Probed(seqOut.value.toLong()) else ProbeOutcome.Rejected(rc)
        }

    override fun connProbePathWith(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): ProbeOutcome =
        memScoped {
            val seqOut = alloc<ULongVar>()
            val rc =
                quiche_conn_probe_path_with(
                    conn.handle.toCPointer()!!,
                    localAddr.toCPointer()!!,
                    localLen.convert(),
                    peerAddr.toCPointer()!!,
                    peerLen.convert(),
                    initialRttNanos.toULong(),
                    seqOut.ptr,
                )
            if (rc >= 0) ProbeOutcome.Probed(seqOut.value.toLong()) else ProbeOutcome.Rejected(rc)
        }

    override fun connNewScid(
        conn: QuicheConn,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int =
        quiche_conn_new_scid(
            conn.handle.toCPointer()!!,
            scidAddr.toCPointer()!!,
            scidLen.convert(),
            resetTokenAddr.toCPointer()!!,
            retireIfNeeded,
            seqOut.toCPointer<ULongVar>()!!,
        )

    override fun connMigrate(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
    ): MigrateOutcome {
        memScoped {
            val seq = alloc<ULongVar>()
            val rc =
                quiche_conn_migrate(
                    conn.handle.toCPointer()!!,
                    localAddr.toCPointer()!!,
                    localLen.convert(),
                    peerAddr.toCPointer()!!,
                    peerLen.convert(),
                    seq.ptr,
                )
            return if (rc >= 0) MigrateOutcome.Migrated(seq.value.toLong()) else MigrateOutcome.Rejected(rc)
        }
    }

    override fun connRetireDcid(
        conn: QuicheConn,
        dcidSeq: Long,
    ): Int = quiche_conn_retire_dcid(conn.handle.toCPointer()!!, dcidSeq.toULong())

    override fun connRetiredScids(conn: QuicheConn): Int = quiche_conn_retired_scids(conn.handle.toCPointer()!!).toInt()

    override fun connDrainRetiredScids(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int {
        // A null iterator is "nothing retired", not a failure — same shape as connPathEventNext's null.
        val iter = quiche_conn_retired_scid_iter(conn.handle.toCPointer()!!) ?: return 0
        return memScoped {
            val idOut = alloc<CPointerVar<UByteVar>>() // const uint8_t **out
            val idLen = alloc<ULongVar>() // size_t *out_len
            var yielded = 0
            try {
                // Runs to completion even once the buffer is full: the iterator has already drained
                // quiche's list, so stopping early would free ids nothing has recorded.
                while (quiche_connection_id_iter_next(iter, idOut.ptr, idLen.ptr)) {
                    val len = idLen.value.toInt()
                    val src = idOut.value
                    if (yielded < maxIds && src != null && len in 1..QUIC_MAX_CONN_ID_LEN) {
                        val slot = (out + yielded.toLong() * RETIRED_SCID_SLOT_BYTES).toCPointer<UByteVar>()!!
                        // `pointed.value`, not `slot[0] = ...`: the indexed setter needs a
                        // `kotlinx.cinterop.set` import this file does not carry, and one write is one
                        // write either way.
                        slot.pointed.value = len.toUByte()
                        // quiche hands back a pointer into memory the iterator owns, so it must be
                        // copied before the free below.
                        memcpy(slot + 1, src, len.convert())
                    }
                    yielded++
                }
            } finally {
                quiche_connection_id_iter_free(iter)
            }
            yielded
        }
    }

    override fun connMigrateSource(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        seqOut: Long,
    ): Int =
        quiche_conn_migrate_source(
            conn.handle.toCPointer()!!,
            localAddr.toCPointer()!!,
            localLen.convert(),
            seqOut.toCPointer<ULongVar>()!!,
        )

    override fun connAvailableDcids(conn: QuicheConn): Long = quiche_conn_available_dcids(conn.handle.toCPointer()!!).toLong()

    override fun connScidsLeft(conn: QuicheConn): Long = quiche_conn_scids_left(conn.handle.toCPointer()!!).toLong()

    override fun connPathEventNext(
        conn: QuicheConn,
        localOut: Long,
        localLenOut: Long,
        peerOut: Long,
        peerLenOut: Long,
    ): QuichePathEventType? {
        val ev = quiche_conn_path_event_next(conn.handle.toCPointer()!!) ?: return null
        val t = quiche_path_event_type(ev).value.toInt()
        when (t) {
            0 ->
                quiche_path_event_new(
                    ev,
                    localOut.toCPointer()!!,
                    localLenOut.toCPointer()!!,
                    peerOut.toCPointer()!!,
                    peerLenOut.toCPointer()!!,
                )
            1 ->
                quiche_path_event_validated(
                    ev,
                    localOut.toCPointer()!!,
                    localLenOut.toCPointer()!!,
                    peerOut.toCPointer()!!,
                    peerLenOut.toCPointer()!!,
                )
            2 ->
                quiche_path_event_failed_validation(
                    ev,
                    localOut.toCPointer()!!,
                    localLenOut.toCPointer()!!,
                    peerOut.toCPointer()!!,
                    peerLenOut.toCPointer()!!,
                )
            3 ->
                quiche_path_event_closed(
                    ev,
                    localOut.toCPointer()!!,
                    localLenOut.toCPointer()!!,
                    peerOut.toCPointer()!!,
                    peerLenOut.toCPointer()!!,
                )
            4 -> {
                // ReusedSourceConnectionId: extra old/new-tuple + CID-seq fields out of scope; surface no addresses.
                localLenOut.toCPointer<UIntVar>()!!.pointed.value = 0u
                peerLenOut.toCPointer<UIntVar>()!!.pointed.value = 0u
            }
            5 ->
                quiche_path_event_peer_migrated(
                    ev,
                    localOut.toCPointer()!!,
                    localLenOut.toCPointer()!!,
                    peerOut.toCPointer()!!,
                    peerLenOut.toCPointer()!!,
                )
            6 ->
                memScoped {
                    // PmtuUpdated: the new PMTU is not surfaced; quiche already sizes its own sends by it.
                    quiche_path_event_pmtu_updated(
                        ev,
                        localOut.toCPointer()!!,
                        localLenOut.toCPointer()!!,
                        peerOut.toCPointer()!!,
                        peerLenOut.toCPointer()!!,
                        alloc<ULongVar>().ptr, // size_t *pmtu
                    )
                }
        }
        quiche_path_event_free(ev)
        return QuichePathEventType.entries[t]
    }

    override fun connActiveScids(conn: QuicheConn): Int = quiche_conn_active_scids(conn.handle.toCPointer()!!).toInt()

    override fun connOwnIds(conn: QuicheConn): OwnIdFacts = OwnIdFacts(quiche_conn_socket_own_ids(conn.handle.toCPointer()!!).toLong())

    override fun connReadSourceIds(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int {
        val iter = quiche_conn_source_ids(conn.handle.toCPointer()!!) ?: return 0
        return memScoped {
            val idOut = alloc<CPointerVar<UByteVar>>()
            val idLen = alloc<ULongVar>()
            var yielded = 0
            try {
                // Runs to completion even once the buffer is full — not because ids would be lost
                // (quiche_conn_source_ids does not drain) but so the return reports the true total,
                // which is what makes an undersized buffer inspectable rather than silent.
                while (quiche_connection_id_iter_next(iter, idOut.ptr, idLen.ptr)) {
                    val len = idLen.value.toInt()
                    val src = idOut.value
                    if (yielded < maxIds && src != null && len in 1..QUIC_MAX_CONN_ID_LEN) {
                        val slot = (out + yielded.toLong() * RETIRED_SCID_SLOT_BYTES).toCPointer<UByteVar>()!!
                        slot.pointed.value = len.toUByte()
                        memcpy(slot + 1, src, len.convert())
                    }
                    yielded++
                }
            } finally {
                quiche_connection_id_iter_free(iter)
            }
            yielded
        }
    }

    // --- Server-side ---

    override fun configLoadCertChainFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int =
        quiche_config_load_cert_chain_from_pem_file(
            config.handle.toCPointer()!!,
            pathAddr.toCPointer<ByteVar>()!!.toKString(),
        )

    override fun configLoadPrivKeyFromPemFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int =
        quiche_config_load_priv_key_from_pem_file(
            config.handle.toCPointer()!!,
            pathAddr.toCPointer<ByteVar>()!!.toKString(),
        )

    override fun configUsePemIdentity(
        config: QuicheConfig,
        chainAddr: Long,
        chainLen: Int,
        keyAddr: Long,
        keyLen: Int,
    ): Int =
        quiche_config_use_pem_identity(
            config.handle.toCPointer()!!,
            chainAddr.toCPointer(),
            chainLen.convert(),
            keyAddr.toCPointer(),
            keyLen.convert(),
        )

    override fun configUsePkcs12Identity(
        config: QuicheConfig,
        storeAddr: Long,
        storeLen: Int,
        passwordAddr: Long,
    ): Int =
        quiche_config_use_pkcs12_identity(
            config.handle.toCPointer()!!,
            storeAddr.toCPointer(),
            storeLen.convert(),
            // The pointer itself (Quiche.def names it under noStringConversion): a String of a password could not be wiped.
            passwordAddr.toCPointer(),
        )

    override fun configLoadVerifyLocationsFromFile(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int =
        quiche_config_load_verify_locations_from_file(
            config.handle.toCPointer()!!,
            pathAddr.toCPointer<ByteVar>()!!.toKString(),
        )

    override fun configLoadVerifyLocationsFromDirectory(
        config: QuicheConfig,
        pathAddr: Long,
    ): Int =
        quiche_config_load_verify_locations_from_directory(
            config.handle.toCPointer()!!,
            pathAddr.toCPointer<ByteVar>()!!.toKString(),
        )

    override fun headerInfo(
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
    ): Int =
        quiche_header_info(
            buf.toCPointer<UByteVar>()!!,
            bufLen.convert(),
            dcil.convert(),
            versionOut.toCPointer<UIntVar>()!!,
            typeOut.toCPointer<UByteVar>()!!,
            scidOut.toCPointer<UByteVar>()!!,
            scidLenOut.toCPointer<ULongVar>()!!,
            dcidOut.toCPointer<UByteVar>()!!,
            dcidLenOut.toCPointer<ULongVar>()!!,
            tokenOut.toCPointer<UByteVar>()!!,
            tokenLenOut.toCPointer<ULongVar>()!!,
        )

    override fun accept(
        scidAddr: Long,
        scidLen: Int,
        odcidAddr: Long,
        odcidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ): QuicheAccept {
        val conn =
            quiche_accept(
                scidAddr.toCPointer<UByteVar>()!!,
                scidLen.convert(),
                odcidAddr.toCPointer<UByteVar>(), // nullable — null when no retry
                odcidLen.convert(),
                localAddr.toCPointer()!!,
                localAddrLen.convert(),
                peerAddr.toCPointer()!!,
                peerAddrLen.convert(),
                config.handle.toCPointer()!!,
            ) ?: return QuicheAccept.Refused
        return QuicheAccept.of(conn.rawValue.toLong())
    }

    override fun retry(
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
    ): Int =
        quiche_retry(
            scidAddr.toCPointer<UByteVar>()!!,
            scidLen.convert(),
            dcidAddr.toCPointer<UByteVar>()!!,
            dcidLen.convert(),
            newScidAddr.toCPointer<UByteVar>()!!,
            newScidLen.convert(),
            tokenAddr.toCPointer<UByteVar>()!!,
            tokenLen.convert(),
            version.convert(),
            outAddr.toCPointer<UByteVar>()!!,
            outLen.convert(),
        ).toInt()

    override fun negotiateVersion(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        outAddr: Long,
        outLen: Int,
    ): Int =
        quiche_negotiate_version(
            scidAddr.toCPointer<UByteVar>()!!,
            scidLen.convert(),
            dcidAddr.toCPointer<UByteVar>()!!,
            dcidLen.convert(),
            outAddr.toCPointer<UByteVar>()!!,
            outLen.convert(),
        ).toInt()

    override fun refuse(
        scidAddr: Long,
        scidLen: Int,
        dcidAddr: Long,
        dcidLen: Int,
        version: Int,
        errorCode: Long,
        outAddr: Long,
        outLen: Int,
    ): Int =
        quiche_refuse(
            scidAddr.toCPointer<UByteVar>()!!,
            scidLen.convert(),
            dcidAddr.toCPointer<UByteVar>()!!,
            dcidLen.convert(),
            version.convert(),
            errorCode.convert(),
            outAddr.toCPointer<UByteVar>()!!,
            outLen.convert(),
        ).toInt()

    // --- Stream iteration ---

    override fun connReadable(conn: QuicheConn): QuicheStreamIter {
        val iter = quiche_conn_readable(conn.handle.toCPointer()!!)
        return QuicheStreamIter(iter?.rawValue?.toLong() ?: 0L)
    }

    override fun connWritable(conn: QuicheConn): QuicheStreamIter {
        val iter = quiche_conn_writable(conn.handle.toCPointer()!!)
        return QuicheStreamIter(iter?.rawValue?.toLong() ?: 0L)
    }

    override fun connStreamWritableNext(conn: QuicheConn): Long = quiche_conn_stream_writable_next(conn.handle.toCPointer()!!)

    override fun streamIterNext(iter: QuicheStreamIter): QuicStreamId? {
        if (iter.isExhausted) return null
        memScoped {
            val streamIdVar = alloc<ULongVar>()
            return if (quiche_stream_iter_next(iter.handle.toCPointer()!!, streamIdVar.ptr)) {
                QuicStreamId(streamIdVar.value.toLong())
            } else {
                null
            }
        }
    }

    override fun streamIterFree(iter: QuicheStreamIter) {
        if (!iter.isExhausted) quiche_stream_iter_free(iter.handle.toCPointer()!!)
    }

    // --- Helpers (recvInfo/sendInfo use native heap allocation) ---

    override fun recvInfoNew(
        fromAddr: Long,
        fromAddrLen: Int,
        toAddr: Long,
        toAddrLen: Int,
    ): QuicheRecvInfo {
        // Make the struct OWN its sockaddr bytes: one allocation holding the quiche_recv_info
        // followed by inline copies of `from` and `to`, with the struct's pointers aimed inside it.
        // quiche_conn_recv then reads memory this allocation owns, not the caller's separately-managed
        // sockaddr buffers (which cache eviction / teardown can free while a queued packet still holds
        // the recv_info — the intermittent SIGSEGV in std_addr_from_c). nativeHeap is malloc-backed
        // (>=8-aligned); from/to are immutable per recv_info so a one-time copy suffices. recvInfoFree
        // frees the single block (the struct address == the allocation base).
        val structSize = sizeOf<quiche_recv_info>()
        val raw = kotlinx.cinterop.nativeHeap.allocArray<ByteVar>(structSize + fromAddrLen + toAddrLen)
        val fromStorage = (raw + structSize)!!
        val toStorage = (raw + (structSize + fromAddrLen))!!
        platform.posix.memcpy(fromStorage, fromAddr.toCPointer<ByteVar>(), fromAddrLen.convert())
        platform.posix.memcpy(toStorage, toAddr.toCPointer<ByteVar>(), toAddrLen.convert())
        val info = raw.reinterpret<quiche_recv_info>().pointed
        info.from = fromStorage.reinterpret()
        info.from_len = fromAddrLen.convert()
        info.to = toStorage.reinterpret()
        info.to_len = toAddrLen.convert()
        return QuicheRecvInfo(raw.rawValue.toLong())
    }

    override fun recvInfoFree(info: QuicheRecvInfo) {
        kotlinx.cinterop.nativeHeap.free(info.handle.toCPointer<quiche_recv_info>()!!.rawValue)
    }

    override fun sendInfoNew(): QuicheSendInfo {
        val info = kotlinx.cinterop.nativeHeap.alloc<quiche_send_info>()
        return QuicheSendInfo(info.ptr.rawValue.toLong())
    }

    override fun sendInfoFree(info: QuicheSendInfo) {
        kotlinx.cinterop.nativeHeap.free(info.handle.toCPointer<quiche_send_info>()!!.rawValue)
    }

    override fun sendInfoToAddr(info: QuicheSendInfo): Long {
        val si = info.handle.toCPointer<quiche_send_info>()!!.pointed
        return si.to.ptr.rawValue
            .toLong()
    }

    override fun sendInfoToAddrLen(info: QuicheSendInfo): Int {
        val si = info.handle.toCPointer<quiche_send_info>()!!.pointed
        return si.to_len.toInt()
    }

    override fun sendInfoFromAddr(info: QuicheSendInfo): Long {
        val si = info.handle.toCPointer<quiche_send_info>()!!.pointed
        return si.from.ptr.rawValue
            .toLong()
    }

    override fun sendInfoFromAddrLen(info: QuicheSendInfo): Int {
        val si = info.handle.toCPointer<quiche_send_info>()!!.pointed
        return si.from_len.toInt()
    }

    override fun sendInfoAtNanos(info: QuicheSendInfo): Long {
        val at =
            info.handle
                .toCPointer<quiche_send_info>()!!
                .pointed.at
        return at.tv_sec.toLong() * 1_000_000_000L + at.tv_nsec.toLong()
    }

    // --- sockaddr decode: the layout is udp's SockAddrWire over this target's layout; only the byte read is ours ---

    override fun sockAddrFamily(addr: Long): Int =
        addr.toCPointer<UByteVar>()!!.let { p -> SockAddrWire.familyOf(hostSockAddrLayout) { p[it].toInt() } }

    override fun sockAddrPort(addr: Long): Int = addr.toCPointer<UByteVar>()!!.let { p -> SockAddrWire.port { p[it].toInt() } }

    override fun sockAddrV4(addr: Long): Long = addr.toCPointer<UByteVar>()!!.let { p -> SockAddrWire.v4 { p[it].toInt() } }

    override fun sockAddrV6Hi(addr: Long): Long = addr.toCPointer<UByteVar>()!!.let { p -> SockAddrWire.v6Hi { p[it].toInt() } }

    override fun sockAddrV6Lo(addr: Long): Long = addr.toCPointer<UByteVar>()!!.let { p -> SockAddrWire.v6Lo { p[it].toInt() } }

    override fun connActivePathRttNanos(conn: QuicheConn): Long =
        memScoped {
            val out = alloc<quiche_path_stats>()
            var index = 0L
            while (quiche_conn_path_stats(conn.handle.toCPointer()!!, index.convert(), out.ptr) >= 0) {
                if (out.active) return@memScoped out.rtt.toLong()
                index++
            }
            NO_RTT_NANOS
        }

    override fun connActivePathProbes(conn: QuicheConn): Long =
        memScoped {
            val out = alloc<quiche_path_stats>()
            var index = 0L
            while (quiche_conn_path_stats(conn.handle.toCPointer()!!, index.convert(), out.ptr) >= 0) {
                if (out.active) return@memScoped activePathProbesOf(index, out.total_pto_count.toLong())
                index++
            }
            NO_ACTIVE_PATH
        }

    private const val QUICHE_ERR_DONE = -1

    /** What `quiche_pin_monotonic_time_nanos` returns when it pinned. */
    private const val PINNED = 1

    private const val QUICHE_ERR_STREAM_RESET = -16
}
