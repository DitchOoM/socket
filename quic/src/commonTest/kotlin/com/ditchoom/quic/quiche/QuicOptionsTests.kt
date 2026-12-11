package com.ditchoom.quic.quiche

import com.ditchoom.buffer.NegativeByteCountException
import com.ditchoom.buffer.bytes
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InvalidQuicOption
import com.ditchoom.quic.InvalidQuicOptionException
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.NetworkMonitorSource
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.transport.ApplicationProtocol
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
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))
        kotlin.test.assertEquals(listOf(ApplicationProtocol.H3), options.applicationProtocols)
        kotlin.test.assertEquals(10_485_760.bytes, options.flowControl.initialMaxData)
        kotlin.test.assertEquals(1350.bytes, options.maxUdpPayloadSize)
        kotlin.test.assertEquals(PeerVerification.Required, options.peerVerification)
    }

    @Test
    fun multipleAlpnProtocols() {
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3, ApplicationProtocol("h3-29")))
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
            FlowControl(initialMaxData = (-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlBidiLocal_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl(initialMaxStreamDataBidiLocal = (-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlBidiRemote_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl(initialMaxStreamDataBidiRemote = (-1).bytes)
        }
    }

    @Test
    fun negativeFlowControlUni_throws() {
        assertFailsWith<NegativeByteCountException> {
            FlowControl(initialMaxStreamDataUni = (-1).bytes)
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
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)).idleTimeout,
        )
        assertEquals<IdleTimeout>(
            IdleTimeout.Never,
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3), idleTimeout = IdleTimeout.Never).idleTimeout,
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
    fun aKeepAliveNoShorterThanABoundedIdleTimeoutIsRefusedWithBoth() {
        for (interval in listOf(10.seconds, 11.seconds)) {
            val refused =
                assertFailsWith<InvalidQuicOptionException> {
                    QuicOptions(
                        applicationProtocols = listOf(ApplicationProtocol.H3),
                        idleTimeout = IdleTimeout.After(10.seconds),
                        keepAlive = KeepAlivePolicy.Every(interval),
                    )
                }
            assertEquals<InvalidQuicOption>(InvalidQuicOption.KeepAliveNotBelowIdleTimeout(interval, 10.seconds), refused.reason)
        }
    }

    @Test
    fun anyKeepAliveBeatsAnIdleTimeoutThatNeverFires() {
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol.H3),
                idleTimeout = IdleTimeout.Never,
                keepAlive = KeepAlivePolicy.Every(1.hours),
            )
        assertEquals<KeepAlivePolicy>(KeepAlivePolicy.Every(1.hours), options.keepAlive)
        assertEquals<KeepAlivePolicy>(KeepAlivePolicy.Off, QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)).keepAlive)
    }

    @Test
    fun aNonPositiveInitialCongestionWindowIsRefusedWithItsPackets() {
        for (packets in listOf(-1L, 0L)) {
            val refused = assertFailsWith<InvalidQuicOptionException> { InitialCongestionWindow.Packets(packets) }
            assertEquals<InvalidQuicOption>(InvalidQuicOption.InitialCongestionWindowNotPositive(packets), refused.reason)
        }
        assertEquals<InitialCongestionWindow>(
            InitialCongestionWindow.EngineDefault,
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)).initialCongestionWindow,
        )
    }

    @Test
    fun datagramsAndTracingAreOffByDefault() {
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))
        assertEquals<DatagramSupport>(DatagramSupport.Disabled, options.datagrams)
        assertEquals<Tracing>(Tracing.Off, options.trace)
        assertEquals<DatagramSupport>(
            DatagramSupport.Enabled(DatagramOptions()),
            options.copy(datagrams = DatagramSupport.Enabled()).datagrams,
        )
    }

    @Test
    fun maxUdpPayloadSizeAtMinimum_succeeds() {
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3), maxUdpPayloadSize = 1200.bytes)
        kotlin.test.assertEquals(1200.bytes, options.maxUdpPayloadSize)
    }

    @Test
    fun incomingStreamsAreDecidedByRoleUnlessChosen() {
        kotlin.test.assertEquals<IncomingStreams>(
            IncomingStreams.ByRole,
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)).incomingStreams,
        )
        val accept = IncomingStreams.Accept(QuicStreamLimit(0u), QuicStreamLimit(3u))
        kotlin.test.assertEquals(
            accept,
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3), incomingStreams = accept).incomingStreams,
        )
    }

    @Test
    fun abortCodesAreComparedByValue() {
        kotlin.test.assertEquals(QuicAbortCodes(), QuicAbortCodes())
        kotlin.test.assertEquals(
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)),
            QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)),
        )
    }

    @Test
    fun dataCopy_preservesAllFields() {
        val original =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol.H3),
                flowControl = FlowControl(initialMaxData = 5_000_000.bytes),
                maxUdpPayloadSize = 1400.bytes,
                migration = MigrationPolicy.Forbidden,
                networkMonitor = NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable),
                peerVerification = PeerVerification.Skipped,
            )
        val copy = original.copy(idleTimeout = IdleTimeout.After(60.seconds))
        kotlin.test.assertEquals(5_000_000.bytes, copy.flowControl.initialMaxData)
        kotlin.test.assertEquals(1400.bytes, copy.maxUdpPayloadSize)
        kotlin.test.assertEquals(MigrationPolicy.Forbidden, copy.migration)
        kotlin.test.assertEquals(NetworkMonitorSource.Supplied(NetworkMonitor.AlwaysAvailable), copy.networkMonitor)
        kotlin.test.assertEquals(PeerVerification.Skipped, copy.peerVerification)
        kotlin.test.assertEquals<IdleTimeout>(IdleTimeout.After(60.seconds), copy.idleTimeout)
    }

    @Test
    fun migrationDefaultsToAutomaticAndProcessDefaultMonitor() {
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))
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
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))
        assertIs<CongestionControl.Bbr2>(options.congestionControl)
    }

    @Test
    fun defaultPacing_isUnlimited() {
        val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))
        assertIs<Pacing.Unlimited>(options.pacing)
    }
}
