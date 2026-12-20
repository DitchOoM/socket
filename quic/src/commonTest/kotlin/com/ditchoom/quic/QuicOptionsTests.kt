package com.ditchoom.quic

import com.ditchoom.buffer.NegativeByteCountException
import com.ditchoom.buffer.bytes
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class QuicOptionsTests {
    @Test
    fun validOptions_constructsSuccessfully() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        kotlin.test.assertEquals(listOf(ApplicationProtocol("h3")), options.applicationProtocols)
        kotlin.test.assertEquals(10_485_760.bytes, options.flowControl.initialMaxData)
        kotlin.test.assertEquals(1452.bytes, options.maxUdpPayloadSize)
        kotlin.test.assertEquals(PeerVerification.Required, options.peerVerification)
    }

    @Test
    fun multipleAlpnProtocols() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"), ApplicationProtocol("h3-29")))
        kotlin.test.assertEquals(2, options.applicationProtocols.size)
    }

    /** An empty ALPN list cannot be written: [Alpn] takes its first protocol as a required argument. */
    @Test
    fun anAlpnAlwaysHasAProtocol() {
        kotlin.test.assertEquals(listOf(ApplicationProtocol("h3")), Alpn("h3").protocols)
    }

    @Test
    fun negativeFlowControlData_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxData((-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlBidiLocal_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxStreamDataBidiLocal((-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlBidiRemote_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxStreamDataBidiRemote((-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlUni_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl.Default.withInitialMaxStreamDataUni((-1).bytes)
        }
    }

    @Test
    fun aNonPositiveIdleTimeoutIsRefusedWithItsDuration() {
        for (duration in listOf((-1).seconds, Duration.ZERO)) {
            val refused = assertFailsWith<InvalidQuicOptionException> { IdleTimeout.After(duration) }
            assertEquals<InvalidQuicOption>(InvalidQuicOption.IdleTimeoutNotPositive(duration), refused.reason)
        }
    }

    @Test
    fun theIdleTimeoutDefaultsToThirtySecondsAndNeverIsItsOwnCase() {
        assertEquals<IdleTimeout>(
            IdleTimeout.After(30.seconds),
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).idleTimeout,
        )
        assertEquals<IdleTimeout>(
            IdleTimeout.Never,
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIdleTimeout(IdleTimeout.Never)
                .idleTimeout,
        )
    }

    @Test
    fun aNonPositiveKeepAliveIsRefusedWithItsInterval() {
        for (interval in listOf((-1).seconds, Duration.ZERO)) {
            val refused = assertFailsWith<InvalidQuicOptionException> { KeepAlivePolicy.Every(interval) }
            assertEquals<InvalidQuicOption>(InvalidQuicOption.KeepAliveNotPositive(interval), refused.reason)
        }
    }

    @Test
    fun keepAliveAndIdleTimeoutBuildInEitherOrderToEqualOptionsWhateverTheirValues() {
        val base = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        for (interval in listOf(9.seconds, 10.seconds, 11.seconds)) {
            val keepAliveFirst = base.withKeepAlive(KeepAlivePolicy.Every(interval)).withIdleTimeout(IdleTimeout.After(10.seconds))
            val idleFirst = base.withIdleTimeout(IdleTimeout.After(10.seconds)).withKeepAlive(KeepAlivePolicy.Every(interval))
            assertEquals(keepAliveFirst, idleFirst)
            assertEquals<KeepAlivePolicy>(KeepAlivePolicy.Every(interval), keepAliveFirst.keepAlive)
        }
    }

    @Test
    fun anyKeepAliveBeatsAnIdleTimeoutThatNeverFires() {
        val options =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIdleTimeout(IdleTimeout.Never)
                .withKeepAlive(KeepAlivePolicy.Every(1.hours))
        assertEquals<KeepAlivePolicy>(KeepAlivePolicy.Every(1.hours), options.keepAlive)
        assertEquals<KeepAlivePolicy>(
            KeepAlivePolicy.Off,
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).keepAlive,
        )
    }

    @Test
    fun aNonPositiveInitialCongestionWindowIsRefusedWithItsPackets() {
        for (packets in listOf(-1L, 0L)) {
            val refused = assertFailsWith<InvalidQuicOptionException> { InitialCongestionWindow.Packets(packets) }
            assertEquals<InvalidQuicOption>(InvalidQuicOption.InitialCongestionWindowNotPositive(packets), refused.reason)
        }
        assertEquals<InitialCongestionWindow>(
            InitialCongestionWindow.EngineDefault,
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).initialCongestionWindow,
        )
    }

    @Test
    fun datagramsAndTracingAreOffByDefault() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertEquals<DatagramSupport>(DatagramSupport.Disabled, options.datagrams)
        assertEquals<Tracing>(Tracing.Off, options.trace)
        assertEquals<DatagramSupport>(
            DatagramSupport.Enabled(DatagramOptions.Default),
            options.withDatagrams(DatagramSupport.Enabled()).datagrams,
        )
    }

    @Test
    fun maxUdpPayloadSizeAtMinimum_succeeds() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).withMaxUdpPayloadSize(1200.bytes)
        kotlin.test.assertEquals(1200.bytes, options.maxUdpPayloadSize)
    }

    @Test
    fun incomingStreamsAreDecidedByRoleUnlessChosen() {
        kotlin.test.assertEquals<IncomingStreams>(
            IncomingStreams.ByRole,
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))).incomingStreams,
        )
        val accept = IncomingStreams.Accept(QuicStreamLimit(0u), QuicStreamLimit(3u))
        kotlin.test.assertEquals(
            accept,
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withIncomingStreams(accept)
                .incomingStreams,
        )
    }

    @Test
    fun abortCodesAreComparedByValue() {
        kotlin.test.assertEquals(QuicAbortCodes.Default, QuicAbortCodes.Default)
        kotlin.test.assertEquals(
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))),
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3"))),
        )
    }

    @Test
    fun dataCopy_preservesAllFields() {
        val original =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("h3")))
                .withFlowControl(FlowControl.Default.withInitialMaxData(5_000_000.bytes))
                .withMaxUdpPayloadSize(1400.bytes)
                .withMigration(MigrationPolicy.Forbidden)
                .withNetworkMonitor(NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable))
                .withPeerVerification(PeerVerification.Skipped)
        val copy = original.withIdleTimeout(IdleTimeout.After(60.seconds))
        kotlin.test.assertEquals(5_000_000.bytes, copy.flowControl.initialMaxData)
        kotlin.test.assertEquals(1400.bytes, copy.maxUdpPayloadSize)
        kotlin.test.assertEquals(MigrationPolicy.Forbidden, copy.migration)
        kotlin.test.assertEquals(NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable), copy.networkMonitor)
        kotlin.test.assertEquals(PeerVerification.Skipped, copy.peerVerification)
        kotlin.test.assertEquals<IdleTimeout>(IdleTimeout.After(60.seconds), copy.idleTimeout)
    }

    @Test
    fun migrationDefaultsToAutomaticAndProcessDefaultMonitor() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        kotlin.test.assertEquals(MigrationPolicy.Automatic, options.migration)
        kotlin.test.assertEquals(NetworkMonitorSource.ProcessDefault, options.networkMonitor)
    }

    @Test
    fun congestionControl_exhaustiveWhen() {
        val algorithms: List<CongestionControl> =
            listOf(
                CongestionControl.Reno,
                CongestionControl.Cubic(),
                CongestionControl.Bbr2,
            )
        for (cc in algorithms) {
            // Compiler enforces exhaustiveness — every branch must be handled
            val name =
                when (cc) {
                    is CongestionControl.Reno -> "reno"
                    is CongestionControl.Cubic -> "cubic(hystart=${cc.enableHystart})"
                    is CongestionControl.Bbr2 -> "bbr2"
                }
            kotlin.test.assertTrue(name.isNotEmpty())
        }
    }

    @Test
    fun pacing_exhaustiveWhen() {
        val configs: List<Pacing> =
            listOf(
                Pacing.Disabled,
                Pacing.Unlimited,
                Pacing.Limited(1_000_000),
            )
        for (p in configs) {
            val desc =
                when (p) {
                    is Pacing.Disabled -> "off"
                    is Pacing.Unlimited -> "on"
                    is Pacing.Limited -> "limited(${p.maxBytesPerSec})"
                }
            kotlin.test.assertTrue(desc.isNotEmpty())
        }
    }

    @Test
    fun pacingLimited_zeroBytesPerSec_throws() {
        assertFailsWith<IllegalArgumentException> {
            Pacing.Limited(0)
        }
    }

    @Test
    fun pacingLimited_negativeBytesPerSec_throws() {
        assertFailsWith<IllegalArgumentException> {
            Pacing.Limited(-1)
        }
    }

    @Test
    fun cubicHystart_defaultTrue() {
        val cubic = CongestionControl.Cubic()
        kotlin.test.assertTrue(cubic.enableHystart)
    }

    @Test
    fun cubicHystart_canDisable() {
        val cubic = CongestionControl.Cubic(enableHystart = false)
        kotlin.test.assertFalse(cubic.enableHystart)
    }

    @Test
    fun defaultCongestionControl_isBbr2() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertIs<CongestionControl.Bbr2>(options.congestionControl)
    }

    @Test
    fun defaultPacing_isUnlimited() {
        val options = QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertIs<Pacing.Unlimited>(options.pacing)
    }
}
