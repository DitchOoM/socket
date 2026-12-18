package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The receive-window ceilings handed to quiche: enough that one stream can fill a fast long path. */
class FlowWindowDefaultsTests {
    @Test
    fun theDefaultStreamCeilingSustainsEightyPercentOfTwoPointFiveGigabitAtFiftyMilliseconds() {
        val handed = windowsHandedToQuiche(QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test"))))
        val perRoundTrip = handed.stream / 2
        val needed = (0.8 * LINK_BYTES_PER_SECOND * 0.051).toLong()
        assertTrue(perRoundTrip >= needed, "stream window ${handed.stream} carries $perRoundTrip per RTT, needs $needed")
        assertTrue(handed.connection >= handed.stream, "connection ${handed.connection} < stream ${handed.stream}")
    }

    @Test
    fun aCallerChosenCeilingIsHandedThroughUnchanged() {
        val fc = FlowControl(maxStreamWindow = 8_000_000.bytes, maxConnectionWindow = 9_000_000.bytes)
        val handed = windowsHandedToQuiche(QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test")), flowControl = fc))
        assertEquals(8_000_000L, handed.stream)
        assertEquals(9_000_000L, handed.connection)
    }

    @Test
    fun theCapsAreQuichesMaximumWindowsAndNeverItsInitialOnes() {
        val fc = FlowControl(maxStreamWindow = 8_000_000.bytes, maxConnectionWindow = 9_000_000.bytes)
        val initials = mutableListOf<Long>()
        val calls =
            object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                override fun setInitialMaxData(v: Long) {
                    initials += v
                }

                override fun setInitialMaxStreamDataBidiLocal(v: Long) {
                    initials += v
                }

                override fun setInitialMaxStreamDataBidiRemote(v: Long) {
                    initials += v
                }

                override fun setInitialMaxStreamDataUni(v: Long) {
                    initials += v
                }
            }
        applyQuicOptions(QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test")), flowControl = fc), calls, QuicRole.Client)
        assertEquals(
            listOf(
                fc.initialMaxData,
                fc.initialMaxStreamDataBidiLocal,
                fc.initialMaxStreamDataBidiRemote,
                fc.initialMaxStreamDataUni,
            ).map {
                it.inWholeBytes
            },
            initials,
        )
    }

    private class Windows(
        val stream: Long,
        val connection: Long,
    )

    private fun windowsHandedToQuiche(options: QuicOptions): Windows {
        var stream = 0L
        var connection = 0L
        val calls =
            object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                override fun setMaxStreamWindow(v: Long) {
                    stream = v
                }

                override fun setMaxConnectionWindow(v: Long) {
                    connection = v
                }
            }
        applyQuicOptions(options, calls, QuicRole.Client)
        return Windows(stream, connection)
    }

    private companion object {
        const val LINK_BYTES_PER_SECOND = 2.5e9 / 8
    }
}
