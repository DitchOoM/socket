package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.Grease
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.CheckInHandshake
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.QuicConfigCalls
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.checkInHandshake
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.giveCheck
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.transport.tls.ApplicationProtocol

/** A quiche config call a client config is built with, by its name. */
internal enum class ConfigCallName {
    MaxIdleTimeout,
    MaxRecvUdpPayloadSize,
    MaxSendUdpPayloadSize,
    InitialMaxData,
    InitialMaxStreamDataBidiLocal,
    InitialMaxStreamDataBidiRemote,
    InitialMaxStreamDataUni,
    InitialMaxStreamsBidi,
    InitialMaxStreamsUni,
    MaxConnectionWindow,
    MaxStreamWindow,
    DisableActiveMigration,
    ActiveConnectionIdLimit,
    VerifyPeer,
    CcAlgorithm,
    Hystart,
    InitialCongestionWindowPackets,
    Pacing,
    MaxPacingRate,
    DiscoverPmtu,
    EarlyData,
    Grease,
    DatagramRecvQueue,
    DatagramSendQueue,
    OfferMultipath,
    KeyLog,
}

/** One config call and its argument; a switch's argument is [ON] or [OFF]. */
internal data class ConfigCall(
    val name: ConfigCallName,
    val value: Long,
) {
    companion object {
        const val ON = 1L
        const val OFF = 0L
    }
}

/**
 * Everything a client's quiche config is built from, as a value: the config calls the options make, the protocols
 * offered, the check of the server that is made in the handshake and the initial RTT. Connects with equal plans on one api share one config.
 */
internal data class ClientConfigPlan(
    val calls: List<ConfigCall>,
    val alpn: List<ApplicationProtocol>,
    val check: CheckInHandshake,
    val initialRttNanos: Long,
)

/** The plan of the config [buildClientConfig] makes from [options] and [handshake]. */
internal fun clientConfigPlan(
    options: QuicClientOptions,
    handshake: HandshakeRule,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
): ClientConfigPlan {
    val recording = RecordedCalls()
    applyClientOptions(options.forQuiche(), recording, ceiling)
    return ClientConfigPlan(recording.calls(), offeredAlpn(options), checkInHandshake(options), handshake.priorNanos())
}

/** A new client config from [options] and [handshake]; freed again if a step fails. */
internal fun buildClientConfig(
    api: QuicheApi,
    options: QuicClientOptions,
    handshake: HandshakeRule,
    factory: BufferFactory,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
): QuicheConfig {
    val config = api.configNew(QUIC_V1)
    return runCatching {
        encodeAlpnList(offeredAlpn(options), factory).use { api.configSetApplicationProtos(config, addressOf(it), it.remaining()) }
        applyClientOptions(options.forQuiche(), ApiQuicConfigCalls(api, config), ceiling)
        handshake.applyTo(api, config)
        giveCheck(api, config, checkInHandshake(options), factory)
        config
    }.onFailure { api.configFree(config) }.getOrThrow()
}

/** The calls [applyClientOptions] makes, in order, as values. */
private class RecordedCalls : QuicConfigCalls {
    private val made = ArrayList<ConfigCall>(ConfigCallName.entries.size)

    fun calls(): List<ConfigCall> = made

    private fun call(
        name: ConfigCallName,
        value: Long,
    ) {
        made.add(ConfigCall(name, value))
    }

    private fun switch(
        name: ConfigCallName,
        on: Boolean,
    ) = call(name, if (on) ConfigCall.ON else ConfigCall.OFF)

    override fun setMaxIdleTimeout(ms: Long) = call(ConfigCallName.MaxIdleTimeout, ms)

    override fun setMaxRecvUdpPayloadSize(size: Long) = call(ConfigCallName.MaxRecvUdpPayloadSize, size)

    override fun setMaxSendUdpPayloadSize(size: Long) = call(ConfigCallName.MaxSendUdpPayloadSize, size)

    override fun setInitialMaxData(v: Long) = call(ConfigCallName.InitialMaxData, v)

    override fun setInitialMaxStreamDataBidiLocal(v: Long) = call(ConfigCallName.InitialMaxStreamDataBidiLocal, v)

    override fun setInitialMaxStreamDataBidiRemote(v: Long) = call(ConfigCallName.InitialMaxStreamDataBidiRemote, v)

    override fun setInitialMaxStreamDataUni(v: Long) = call(ConfigCallName.InitialMaxStreamDataUni, v)

    override fun setInitialMaxStreamsBidi(v: Long) = call(ConfigCallName.InitialMaxStreamsBidi, v)

    override fun setInitialMaxStreamsUni(v: Long) = call(ConfigCallName.InitialMaxStreamsUni, v)

    override fun setMaxConnectionWindow(v: Long) = call(ConfigCallName.MaxConnectionWindow, v)

    override fun setMaxStreamWindow(v: Long) = call(ConfigCallName.MaxStreamWindow, v)

    override fun setDisableActiveMigration(v: Boolean) = switch(ConfigCallName.DisableActiveMigration, v)

    override fun setActiveConnectionIdLimit(v: Long) = call(ConfigCallName.ActiveConnectionIdLimit, v)

    override fun verifyPeer(v: Boolean) = switch(ConfigCallName.VerifyPeer, v)

    override fun setCcAlgorithm(algo: Int) = call(ConfigCallName.CcAlgorithm, algo.toLong())

    override fun enableHystart(v: Boolean) = switch(ConfigCallName.Hystart, v)

    override fun setInitialCongestionWindowPackets(packets: Long) = call(ConfigCallName.InitialCongestionWindowPackets, packets)

    override fun enablePacing(v: Boolean) = switch(ConfigCallName.Pacing, v)

    override fun setMaxPacingRate(v: Long) = call(ConfigCallName.MaxPacingRate, v)

    override fun discoverPmtu(v: Boolean) = switch(ConfigCallName.DiscoverPmtu, v)

    override fun enableEarlyData() = call(ConfigCallName.EarlyData, ConfigCall.ON)

    override fun grease(v: Boolean) = switch(ConfigCallName.Grease, v)

    override fun enableDgram(
        recvQueueLen: Long,
        sendQueueLen: Long,
    ) {
        call(ConfigCallName.DatagramRecvQueue, recvQueueLen)
        call(ConfigCallName.DatagramSendQueue, sendQueueLen)
    }

    override fun offerMultipath(largest: MultipathId) = call(ConfigCallName.OfferMultipath, largest.value.toLong())

    override fun logKeys() = call(ConfigCallName.KeyLog, ConfigCall.ON)
}

private const val QUIC_V1 = 1

/**
 * The application protocols a client offers: its ticket's alone when it sends 0-RTT, so early bytes are read under the
 * protocol they were written for ([verdictOn] refused a connect whose options do not list it), and its options' otherwise.
 */
internal fun offeredAlpn(options: QuicClientOptions): List<ApplicationProtocol> =
    when (val resumption = options.resumption) {
        is QuicResumption.None, is QuicResumption.Resume -> options.applicationProtocols
        is QuicResumption.ResumeWithEarlyData -> listOf(resumption.ticket.protocol)
    }
