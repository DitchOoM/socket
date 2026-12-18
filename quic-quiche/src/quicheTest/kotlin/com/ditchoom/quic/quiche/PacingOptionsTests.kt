package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.quic.tuning.Pacing
import com.ditchoom.transport.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals

/** Pacing is always on in the config handed to quiche; [Pacing.Limited] adds only a rate cap; congestion control stays as chosen. */
class PacingOptionsTests {
    private class Seen {
        val pacingEnabled = mutableListOf<Boolean>()
        val maxRates = mutableListOf<Long>()
        val algorithms = mutableListOf<String>()
    }

    private fun seen(options: QuicOptions): Seen {
        val seen = Seen()
        val calls =
            object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                override fun enablePacing(v: Boolean) {
                    seen.pacingEnabled += v
                }

                override fun setMaxPacingRate(v: Long) {
                    seen.maxRates += v
                }

                override fun setCcAlgorithm(v: Int) {
                    seen.algorithms += v.toString()
                }
            }
        applyQuicOptions(options, calls, QuicRole.Client)
        return seen
    }

    private fun options(
        pacing: Pacing = Pacing.Automatic,
        cc: CongestionControl = CongestionControl.Bbr2,
    ) = QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test")), pacing = pacing, congestionControl = cc)

    @Test
    fun automaticPacingIsOnWithNoRateCap() {
        val seen = seen(options())
        assertEquals(listOf(true), seen.pacingEnabled)
        assertEquals(emptyList(), seen.maxRates)
    }

    @Test
    fun limitedPacingIsOnWithTheRateAsACap() {
        val seen = seen(options(pacing = Pacing.Limited(1_500_000)))
        assertEquals(listOf(true), seen.pacingEnabled)
        assertEquals(listOf(1_500_000L), seen.maxRates)
    }

    @Test
    fun pacingStaysOnWhateverTheCongestionControl() {
        for (cc in listOf(CongestionControl.Bbr2, CongestionControl.Cubic(), CongestionControl.Reno)) {
            assertEquals(listOf(true), seen(options(cc = cc)).pacingEnabled, "$cc")
        }
    }

    @Test
    fun theDefaultCongestionControlIsBbr2AndAnExplicitChoiceIsKept() {
        val bbr = seen(options()).algorithms
        val cubic = seen(options(cc = CongestionControl.Cubic())).algorithms
        val reno = seen(options(cc = CongestionControl.Reno)).algorithms
        assertEquals(1, bbr.size)
        assertEquals(1, cubic.size)
        assertEquals(1, reno.size)
        assertEquals(3, setOf(bbr.single(), cubic.single(), reno.single()).size)
    }
}
