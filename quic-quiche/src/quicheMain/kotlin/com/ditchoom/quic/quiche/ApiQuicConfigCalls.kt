package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal

/** Adapts [QuicheApi] to the platform-neutral [QuicConfigCalls] interface. */
internal class ApiQuicConfigCalls(
    private val api: QuicheApi,
    private val cfg: QuicheConfig,
) : QuicConfigCalls {
    override fun setMaxIdleTimeout(ms: Long) = api.configSetMaxIdleTimeout(cfg, ms)

    override fun setMaxRecvUdpPayloadSize(size: Long) = api.configSetMaxRecvUdpPayloadSize(cfg, size)

    override fun setMaxSendUdpPayloadSize(size: Long) = api.configSetMaxSendUdpPayloadSize(cfg, size)

    override fun setInitialMaxData(v: Long) = api.configSetInitialMaxData(cfg, v)

    override fun setInitialMaxStreamDataBidiLocal(v: Long) = api.configSetInitialMaxStreamDataBidiLocal(cfg, v)

    override fun setInitialMaxStreamDataBidiRemote(v: Long) = api.configSetInitialMaxStreamDataBidiRemote(cfg, v)

    override fun setInitialMaxStreamDataUni(v: Long) = api.configSetInitialMaxStreamDataUni(cfg, v)

    override fun setInitialMaxStreamsBidi(v: Long) = api.configSetInitialMaxStreamsBidi(cfg, v)

    override fun setInitialMaxStreamsUni(v: Long) = api.configSetInitialMaxStreamsUni(cfg, v)

    override fun setMaxConnectionWindow(v: Long) = api.configSetMaxConnectionWindow(cfg, v)

    override fun setMaxStreamWindow(v: Long) = api.configSetMaxStreamWindow(cfg, v)

    override fun setDisableActiveMigration(v: Boolean) = api.configSetDisableActiveMigration(cfg, v)

    override fun setActiveConnectionIdLimit(v: Long) = api.configSetActiveConnectionIdLimit(cfg, v)

    override fun verifyPeer(v: Boolean) = api.configVerifyPeer(cfg, v)

    override fun setCcAlgorithm(algo: Int) = api.configSetCcAlgorithm(cfg, algo)

    override fun enableHystart(v: Boolean) = api.configEnableHystart(cfg, v)

    override fun setInitialCongestionWindowPackets(packets: Long) = api.configSetInitialCongestionWindowPackets(cfg, packets)

    override fun enablePacing(v: Boolean) = api.configEnablePacing(cfg, v)

    override fun setMaxPacingRate(v: Long) = api.configSetMaxPacingRate(cfg, v)

    override fun discoverPmtu(v: Boolean) = api.configDiscoverPmtu(cfg, v)

    override fun enableEarlyData() = api.configEnableEarlyData(cfg)

    override fun grease(v: Boolean) = api.configGrease(cfg, v)

    override fun enableDgram(
        recvQueueLen: Long,
        sendQueueLen: Long,
    ) = api.configEnableDgram(cfg, true, recvQueueLen, sendQueueLen)

    override fun offerMultipath(largest: MultipathId) {
        val answer = api.configOfferMultipath(cfg, largest)
        if (answer != 0) throw MultipathOfferRefused(largest, answer)
    }

    override fun logKeys() = api.configLogKeys(cfg)
}

/** Quiche holds fewer paths than up to [largest], or has none to offer: [quicheError]. [PATHS_OFFERED] is a number it takes. */
internal class MultipathOfferRefused(
    val largest: MultipathId,
    val quicheError: Int,
) : IllegalStateException("quiche refused to offer path ids up to ${largest.value} (error $quicheError)")

/**
 * Loads the trust anchors a server is verified against into [config]: the caller's own, else the platform's default store where the chain is
 * checked. A config starts with none, so these are all it trusts. A default store with nothing in it raises
 * [com.ditchoom.quic.NoTrustAnchorsException].
 */
internal expect fun loadTrustAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    quicOptions: QuicClientOptions,
    bufferFactory: BufferFactory,
)

/**
 * Loads [pems], the authorities an app named, and no others. One that BoringSSL cannot read, though it was an authority when the roots were
 * made, is refused ([QuicRefusal.Option.Trust.RootsNotRead]).
 */
internal expect fun loadNamedAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    pems: List<String>,
    bufferFactory: BufferFactory,
)
