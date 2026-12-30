package com.ditchoom.quic.quiche

import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.conn.DatagramRule
import com.ditchoom.quic.quiche.core.conn.KeepAliveRule
import com.ditchoom.quic.quiche.core.edge.LONGEST_PROBE_WAIT
import com.ditchoom.quic.quiche.core.edge.datagramRuleOf
import com.ditchoom.quic.quiche.core.edge.keepAliveRuleOf
import com.ditchoom.quic.quiche.core.edge.probeCapOf
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Each case of the sealed [QuicOptions] choices, as the quiche config and the core's rules receive it. */
class QuicOptionsAtTheQuicheEdgeTests {
    private val base = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))

    @Test
    fun aBoundedIdleTimeoutIsHandedToQuicheInMilliseconds() {
        assertEquals(
            listOf(
                "idle 12000",
            ),
            handed(base.withIdleTimeout((IdleTimeout.After.of(12.seconds) as IdleTimeout.After.Made.Ok).timeout)).filter {
                it.startsWith("idle")
            },
        )
        assertEquals(
            12.seconds.inWholeNanoseconds,
            probeCapOf(base.withIdleTimeout((IdleTimeout.After.of(12.seconds) as IdleTimeout.After.Made.Ok).timeout)).nanos,
        )
    }

    @Test
    fun anIdleTimeoutThatNeverFiresIsQuichesZero() {
        assertEquals(listOf("idle 0"), handed(base.withIdleTimeout(IdleTimeout.Never)).filter { it.startsWith("idle") })
        assertEquals(LONGEST_PROBE_WAIT, probeCapOf(base.withIdleTimeout(IdleTimeout.Never)).nanos)
    }

    /** Red when the probe backs off to the idle timeout whatever it is. */
    @Test
    fun aLongIdleTimeoutDoesNotMakeTheProbeSlower() = assertEquals(LONGEST_PROBE_WAIT, probeCapOf(QuicClientOptions.Default).nanos)

    @Test
    fun theEngineDefaultWindowSetsNothingAndAnExplicitOneIsHandedThrough() {
        assertEquals(emptyList(), handed(base).filter { it.startsWith("cwnd") })
        val explicit =
            base.withInitialCongestionWindow(
                (InitialCongestionWindow.Packets.of(40) as InitialCongestionWindow.Packets.Made.Ok).window,
            )
        assertEquals(listOf("cwnd 40"), handed(explicit).filter { it.startsWith("cwnd") })
    }

    @Test
    fun disabledDatagramsEnableNothingAndEnabledOnesHandTheirQueueLengths() {
        assertEquals(emptyList(), handed(base).filter { it.startsWith("dgram") })
        assertIs<DatagramRule.Off>(datagramRuleOf(base))
        val enabled =
            base.withDatagrams(
                DatagramSupport.Enabled(
                    DatagramOptions.Default
                        .withRecvQueueLen(
                            (DatagramQueueLength.of(7) as DatagramQueueLength.Made.Ok).length,
                        ).withSendQueueLen((DatagramQueueLength.of(5) as DatagramQueueLength.Made.Ok).length),
                ),
            )
        assertEquals(listOf("dgram 7 5"), handed(enabled).filter { it.startsWith("dgram") })
        val rule = assertIs<DatagramRule.On>(datagramRuleOf(enabled))
        assertEquals(7, rule.bound)
        assertEquals(5, rule.sendBound)
    }

    @Test
    fun noKeepAliveIsTheOffRuleAndAnIntervalIsItsNanoseconds() {
        assertIs<KeepAliveRule.Off>(keepAliveRuleOf(base))
        val every =
            assertIs<KeepAliveRule.Every>(
                keepAliveRuleOf(base.withKeepAlive((KeepAlivePolicy.Every.of(5.seconds) as KeepAlivePolicy.Every.Made.Ok).policy)),
            )
        assertEquals(5.seconds.inWholeNanoseconds, every.intervalNanos)
    }

    @Test
    fun aCapturedTraceInstallsTheKeyLogAndNoTraceLeavesItToTheEnvironment() {
        val captured = base.withTrace(Tracing.Captured(QuicTraceCapture.sharing(TraceSink { })))
        assertEquals(listOf("keylog"), handed(captured).filter { it == "keylog" })
        val offInstalls =
            when (keyLogDirectory()) {
                EnvironmentSetting.Unset -> emptyList()
                is EnvironmentSetting.Value -> listOf("keylog")
            }
        assertEquals(offInstalls, handed(base).filter { it == "keylog" })
    }

    private fun handed(options: QuicClientOptions): List<String> {
        val calls = mutableListOf<String>()
        val recording =
            object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                override fun setMaxIdleTimeout(ms: Long) {
                    calls += "idle $ms"
                }

                override fun setInitialCongestionWindowPackets(packets: Long) {
                    calls += "cwnd $packets"
                }

                override fun enableDgram(
                    recvQueueLen: Long,
                    sendQueueLen: Long,
                ) {
                    calls += "dgram $recvQueueLen $sendQueueLen"
                }

                override fun logKeys() {
                    calls += "keylog"
                }
            }
        applyQuicOptions(options, recording)
        return calls
    }
}
