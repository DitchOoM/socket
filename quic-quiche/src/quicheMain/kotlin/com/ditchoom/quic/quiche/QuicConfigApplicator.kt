package com.ditchoom.quic.quiche

import com.ditchoom.io.Deadline
import com.ditchoom.quic.CertificateHashVerification
import com.ditchoom.quic.DEFAULT_STREAM_DEADLINE
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.Grease
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.ServerEarlyData
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing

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
 * - serverCertificateHashes pinning is enforced post-handshake against quiche_conn_peer_cert() by
 *   the connect path, NOT by quiche's chain verifier. Under the default HashOnly (browser parity:
 *   the leaf hash is the sole trust check) we turn quiche's verify_peer OFF, so the handshake
 *   completes against a self-signed / ephemeral leaf with no CA. RequireBoth additionally demands
 *   the chain validate, so verify_peer stays ON (a self-signed leaf is then rejected even on a hash
 *   match — the browser cannot express this mode).
 * - With no pinned hashes: verify unless explicitly disabled, and always verify when CA anchors are
 *   pinned (trustedCaCertificatesPem implies verification against those anchors regardless of
 *   verifyPeer; anchors are loaded by the platform connect path).
 */
internal fun resolveVerifyPeer(options: QuicOptions): Boolean =
    if (options.serverCertificateHashes.isNotEmpty()) {
        options.certificateHashVerification == CertificateHashVerification.RequireBoth
    } else {
        options.peerVerification == PeerVerification.Required || options.trustedCaCertificatesPem.isNotEmpty()
    }

/** The [Deadline] every stream on a connection built from [options] gets: [QuicOptions.streamReadPolicy]. */
internal fun resolveStreamReadPolicy(options: QuicOptions): Deadline = options.streamReadPolicy

/**
 * The [Deadline] every stream on a connection built from [options] gets. Deliberately NOT following
 * [QuicOptions.streamReadPolicy] — matching [Deadline]'s own doc ("an infinite write is rarely
 * wanted") and the precedent already set by the WebTransport streams
 * (`http3`'s `WebTransportStreams.kt`), which keep `writePolicy = Bounded` even though their
 * `readPolicy` is [Deadline.UntilClosed]: a write that cannot drain — the peer stopped reading, flow
 * control never reopens — is a real condition worth surfacing as an error, unlike a read simply
 * waiting for the next message on an otherwise-idle persistent stream.
 */
internal fun resolveStreamWritePolicy(options: QuicOptions): Deadline = Deadline.Within(DEFAULT_STREAM_DEADLINE)

/**
 * Whether a quiche config for [role] enables 0-RTT. A server accepts it when [QuicOptions.earlyData]
 * says so; a client offers it only on a connection whose [QuicOptions.resumption] carries early data —
 * never implicitly, since 0-RTT data can be replayed (RFC 8446 §8).
 */
internal fun earlyDataEnabled(
    options: QuicOptions,
    role: QuicRole,
): Boolean =
    when (role) {
        QuicRole.Server -> options.earlyData == ServerEarlyData.Accepted
        QuicRole.Client ->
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
 * Apply all [QuicOptions] to a quiche config for [role] via platform-specific [calls].
 *
 * This is the single source of truth for config sequencing — JVM and Linux
 * both delegate here instead of duplicating the logic.
 */
internal fun applyQuicOptions(
    options: QuicOptions,
    calls: QuicConfigCalls,
    role: QuicRole,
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
    // The caps quiche's autotuner grows each receive window up to; the windows start at the initial values above.
    calls.setMaxConnectionWindow(fc.maxConnectionWindow.inWholeBytes)
    calls.setMaxStreamWindow(fc.maxStreamWindow.inWholeBytes)

    // RFC 9000 §18.2. An exhaustive `when`, not a boolean read: the wire parameter and the reactor are
    // now one decision, so a new MigrationPolicy case cannot be added without answering here what it
    // tells the peer.
    calls.setDisableActiveMigration(
        when (options.migration) {
            MigrationPolicy.Forbidden, is MigrationPolicy.Pinned -> true
            MigrationPolicy.Manual, MigrationPolicy.Automatic -> false
        },
    )
    calls.setActiveConnectionIdLimit(options.activeConnectionIdLimit)
    // Peer verification policy — see [resolveVerifyPeer].
    calls.verifyPeer(resolveVerifyPeer(options))

    // Congestion control
    calls.setCcAlgorithm(options.congestionControl.quicheValue)
    when (val cc = options.congestionControl) {
        is CongestionControl.Cubic -> calls.enableHystart(cc.enableHystart)
        is CongestionControl.Reno, is CongestionControl.Bbr2 -> {}
    }
    when (val window = options.initialCongestionWindow) {
        is InitialCongestionWindow.EngineDefault -> Unit
        is InitialCongestionWindow.Packets -> calls.setInitialCongestionWindowPackets(window.packets)
    }

    // Pacing
    // Always on; only BBR2 paces in quiche (Cubic and Reno release at once whatever is set here).
    calls.enablePacing(true)
    when (val pacing = options.pacing) {
        is Pacing.Automatic -> Unit
        is Pacing.Limited -> calls.setMaxPacingRate(pacing.maxBytesPerSec)
    }

    calls.discoverPmtu(options.pmtuDiscovery == PmtuDiscovery.Probing)
    if (earlyDataEnabled(options, role)) calls.enableEarlyData()
    calls.grease(options.grease == Grease.Sent)

    // Unreliable datagrams (RFC 9221) — only when explicitly enabled.
    when (val datagrams = options.datagrams) {
        is DatagramSupport.Disabled -> Unit
        is DatagramSupport.Enabled ->
            calls.enableDgram(datagrams.options.recvQueueLen.toLong(), datagrams.options.sendQueueLen.toLong())
    }

    if (trafficSecretsNameable(options)) calls.logKeys()
}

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
