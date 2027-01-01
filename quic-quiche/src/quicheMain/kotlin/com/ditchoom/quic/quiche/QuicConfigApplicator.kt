package com.ditchoom.quic.quiche

import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.Grease
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.ServerMigration
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.path.IdsAhead
import com.ditchoom.quic.quiche.core.path.PATHS_AHEAD
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.quic.tuning.SlowStart
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi

/**
 * Platform-neutral bindings for quiche config calls.
 *
 * Each platform implements this with its native API (JNI/FFM on JVM, cinterop on Linux).
 * The shared [applyQuicOptions] function drives the config sequence — platforms only supply
 * the leaf-level native calls.
 */
internal interface QuicConfigCalls {
    fun setMaxIdleTimeout(ms: Long)

    fun setMaxRecvUdpPayloadSize(size: Long)

    fun setMaxSendUdpPayloadSize(size: Long)

    fun setInitialMaxData(v: Long)

    fun setInitialMaxStreamDataBidiLocal(v: Long)

    fun setInitialMaxStreamDataBidiRemote(v: Long)

    fun setInitialMaxStreamDataUni(v: Long)

    fun setInitialMaxStreamsBidi(v: Long)

    fun setInitialMaxStreamsUni(v: Long)

    fun setMaxConnectionWindow(v: Long)

    fun setMaxStreamWindow(v: Long)

    fun setDisableActiveMigration(v: Boolean)

    fun setActiveConnectionIdLimit(v: Long)

    fun verifyPeer(v: Boolean)

    fun setCcAlgorithm(algo: Int)

    fun enableHystart(v: Boolean)

    fun setInitialCongestionWindowPackets(packets: Long)

    fun enablePacing(v: Boolean)

    fun setMaxPacingRate(v: Long)

    fun discoverPmtu(v: Boolean)

    fun enableEarlyData()

    fun grease(v: Boolean)

    /** Enable unreliable DATAGRAM frames (RFC 9221) with the given receive/send queue lengths. */
    fun enableDgram(
        recvQueueLen: Long,
        sendQueueLen: Long,
    )

    /** Offer the peer paths with ids up to [largest] (RFC 10069); a config that is not told offers none. */
    fun offerMultipath(largest: MultipathId)

    /** Install the TLS key-log callback; a connection writes secrets only once its own key log is named. */
    fun logKeys()
}

/**
 * Resolve whether quiche's chain verifier (`verify_peer`) ends up ON for these [options].
 *
 * Single source of truth shared by [applyQuicOptions] and the platform connect paths — the
 * latter use it to decide whether platform-default CA anchors must be loaded when the caller
 * pinned none of their own (otherwise a `verify_peer = true` handshake has no trust store and
 * every real server is rejected with TLS `certificate_unknown` (alert 48)).
 *
 * ON for [CertificateCheck.Required] and [CertificateCheck.PinnedKey], which quiche is given ([giveCheck]). A certificate named by its hash and the app's own verifiers are asked after the handshake, against
 * quiche_conn_peer_cert() and by the connect path, NOT by quiche's chain verifier: with [CertificateCheck.ShortLivedCertificate] or
 * [CertificateCheck.VerifiersOnly] the handshake completes against a self-signed leaf with no CA, and what decides comes then.
 */
@OptIn(InsecureTlsApi::class)
internal fun resolveVerifyPeer(options: QuicClientOptions): Boolean =
    when (options.certificateCheck) {
        is CertificateCheck.Required, is CertificateCheck.PinnedKey -> true
        is CertificateCheck.ShortLivedCertificate,
        is CertificateCheck.VerifiersOnly,
        CertificateCheck.Skipped,
        -> false
    }

/**
 * Whether a quiche config enables 0-RTT. A server accepts it when [QuicServerOptions.earlyData]
 * says so; a client offers it only on a connection whose [QuicClientOptions.resumption] carries early data —
 * never implicitly, since 0-RTT data can be replayed (RFC 8446 §8).
 */
internal fun earlyDataEnabled(options: QuicOptions): Boolean =
    when (options) {
        is QuicServerOptions -> options.earlyData == EarlyDataRule.Accepted
        is QuicClientOptions ->
            when (options.resumption) {
                QuicResumption.None, is QuicResumption.Resume -> false
                is QuicResumption.ResumeWithEarlyData -> true
            }
    }

/**
 * The UDP payload an endpoint advertises it receives (`max_udp_payload_size`, RFC 9000 §18.2), which is also as far as
 * quiche's path MTU discovery probes: the options' [QuicOptions.maxUdpPayloadSize], or its path's interface ceiling.
 */
internal sealed interface ReceiveCeiling {
    /** The options' size, which the endpoint also sends. */
    data object OfOptions : ReceiveCeiling

    /**
     * [payload] bytes, above the options' size: the path's outgoing interface carries it, so discovery's first probe asks
     * for [payload] at once. The options' size stays the send size of any path quiche opens without discovery.
     */
    class OfPath(
        val payload: Int,
    ) : ReceiveCeiling
}

/**
 * Apply all of [options] to a quiche config via platform-specific [calls]. A server's asks no client for a certificate: the server that wants
 * one says so after this.
 *
 * This is the single source of truth for config sequencing — JVM and Linux
 * both delegate here instead of duplicating the logic.
 */
internal fun applyQuicOptions(
    options: QuicOptions,
    calls: QuicConfigCalls,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
) {
    // Transport
    calls.setMaxIdleTimeout(quicheIdleTimeoutMillis(options.idleTimeout))
    calls.setMaxRecvUdpPayloadSize(
        when (ceiling) {
            is ReceiveCeiling.OfOptions -> options.maxUdpPayloadSize.inWholeBytes
            is ReceiveCeiling.OfPath -> ceiling.payload.toLong()
        },
    )
    calls.setMaxSendUdpPayloadSize(options.maxUdpPayloadSize.inWholeBytes)

    // Flow control
    val fc = options.flowControl
    calls.setInitialMaxData(fc.initialMaxData.inWholeBytes)
    calls.setInitialMaxStreamDataBidiLocal(fc.initialMaxStreamDataBidiLocal.inWholeBytes)
    calls.setInitialMaxStreamDataBidiRemote(fc.initialMaxStreamDataBidiRemote.inWholeBytes)
    calls.setInitialMaxStreamDataUni(fc.initialMaxStreamDataUni.inWholeBytes)
    when (val incoming = options.incomingStreams) {
        is IncomingStreams.Refuse -> {
            calls.setInitialMaxStreamsBidi(0L)
            calls.setInitialMaxStreamsUni(0L)
        }
        is IncomingStreams.Accept -> {
            calls.setInitialMaxStreamsBidi(incoming.bidirectional.streams.toLong())
            calls.setInitialMaxStreamsUni(incoming.unidirectional.streams.toLong())
        }
        // The core resolves ByRole by role before it gets here; this arm answers the server default.
        is IncomingStreams.ByRole -> {
            calls.setInitialMaxStreamsBidi(QuicStreamLimit.Default.streams.toLong())
            calls.setInitialMaxStreamsUni(QuicStreamLimit.Default.streams.toLong())
        }
    }
    calls.setMaxConnectionWindow(fc.maxConnectionWindow.size.inWholeBytes)
    calls.setMaxStreamWindow(fc.maxStreamWindow.size.inWholeBytes)

    // RFC 9000 §18.2. An exhaustive `when`, not a boolean read: a new case cannot be added without answering here what it tells
    // the peer. Only a server forbids: a client's disable_active_migration would bind the server's use of a new local address, and a
    // server never takes one (RFC 9000 §9) but at its preferred_address, which the parameter does not forbid; ClientMigration.Never says nothing.
    calls.setDisableActiveMigration(
        when (options) {
            is QuicClientOptions ->
                when (options.migration) {
                    ClientMigration.WhenPossible, ClientMigration.Never -> false
                }
            is QuicServerOptions ->
                when (options.migration) {
                    ServerMigration.Forbidden -> true
                    ServerMigration.Allowed -> false
                }
        },
    )
    calls.setActiveConnectionIdLimit(options.activeConnectionIdLimit)
    calls.verifyPeer(
        when (options) {
            is QuicClientOptions -> resolveVerifyPeer(options)
            is QuicServerOptions -> false
        },
    )

    // Congestion control
    calls.setCcAlgorithm(options.congestionControl.quicheValue)
    when (val cc = options.congestionControl) {
        is CongestionControl.Cubic -> calls.enableHystart(cc.slowStart == SlowStart.LeavesEarly)
        is CongestionControl.Reno, is CongestionControl.Bbr2 -> {}
    }
    when (val window = options.initialCongestionWindow) {
        is InitialCongestionWindow.EngineDefault -> Unit
        is InitialCongestionWindow.Packets -> calls.setInitialCongestionWindowPackets(window.packets)
    }

    // Pacing
    when (val pacing = options.pacing) {
        is Pacing.Disabled -> calls.enablePacing(false)
        is Pacing.Unlimited -> calls.enablePacing(true)
        is Pacing.Limited -> {
            calls.enablePacing(true)
            calls.setMaxPacingRate(pacing.maxBytesPerSec)
        }
    }

    calls.discoverPmtu(options.pmtuDiscovery == PmtuDiscovery.Probing)
    if (earlyDataEnabled(options)) calls.enableEarlyData()
    calls.grease(options.grease == Grease.Sent)

    // Unreliable datagrams (RFC 9221) — only when explicitly enabled.
    when (val datagrams = options.datagrams) {
        is DatagramSupport.Disabled -> Unit
        is DatagramSupport.Enabled ->
            calls.enableDgram(datagrams.options.recvQueueLen.toLong(), datagrams.options.sendQueueLen.toLong())
    }

    when (options.multipath) {
        is QuicMultipath.Off -> Unit
        is QuicMultipath.OneSpare -> calls.offerMultipath(PATHS_OFFERED)
    }

    if (trafficSecretsNameable(options)) calls.logKeys()
}

/**
 * The largest path id an endpoint allows at first: the handshake's path and [PATHS_AHEAD] more. The limit goes up as they are used
 * ([IdsAhead]), since the id of a path that ended is never used again.
 */
internal val PATHS_OFFERED = MultipathId(MultipathId.First.value + PATHS_AHEAD)

/**
 * Whether a connection built from [options] can name a TLS key log: its trace capture can, and so can the
 * `QUIC_KEYLOG_DIR` environment. Only then does its config carry quiche's key-log callback.
 */
internal fun trafficSecretsNameable(options: QuicOptions): Boolean =
    when (options.trace) {
        is Tracing.Captured -> true
        is Tracing.Off ->
            when (keyLogDirectory()) {
                EnvironmentSetting.Unset -> false
                is EnvironmentSetting.Value -> true
            }
    }

/** quiche's `max_idle_timeout` in milliseconds for [idleTimeout], where 0 is quiche's "no idle timeout". */
internal fun quicheIdleTimeoutMillis(idleTimeout: IdleTimeout): Long =
    when (idleTimeout) {
        is IdleTimeout.After -> idleTimeout.duration.inWholeMilliseconds
        is IdleTimeout.Never -> 0L
    }
