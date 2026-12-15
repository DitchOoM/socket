package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.http.Scheme
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** A wait of [Duration.INFINITE] never falls due, whatever the clock reads when it starts. */
class UnboundedWaitTest {
    private val aYear = 365.days.inWholeNanoseconds

    @Test
    fun settingsThatAreNeverAnsweredDoNotFailAnUnboundedConnection() {
        val settings = H2Settings.Default.withSettingsWait(Duration.INFINITE)
        val client = H2Client(settings, Scheme.Http, BufferFactory.managed())
        val h = MachineHarness(client, VirtualClock().also { it.advance(1_000) }, 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        h.flush()
        assertTrue(!h.isEnded, "an unbounded settings wait failed the connection at once")
        h.advance(aYear)
        assertTrue(!h.isEnded)
    }

    @Test
    fun anUnansweredProbeDoesNotFailAnUnboundedConnection() {
        val rig = Rig(H2Settings.Default.withPingWait(Duration.INFINITE))
        rig.h.advance(1_000)
        rig.frames()
        rig.h.probe()
        rig.h.flush()
        assertTrue(!rig.h.isEnded, "an unbounded ping wait failed the connection at once")
        rig.h.advance(aYear)
        assertTrue(!rig.h.isEnded)
    }

    @Test
    fun aClosedLinkIsNotLetGoAtOnceUnderAnUnboundedCloseWait() {
        val rig = Rig(H2Settings.Default.withCloseWait(Duration.INFINITE))
        rig.h.advance(1_000)
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.client.close()
        rig.frames()
        rig.feed(headers(1, END_STREAM, status200))
        rig.h.flush()
        assertTrue(!rig.h.isEnded, "an unbounded close wait let the link go at once")
        rig.h.advance(aYear)
        assertTrue(!rig.h.isEnded)
    }
}
