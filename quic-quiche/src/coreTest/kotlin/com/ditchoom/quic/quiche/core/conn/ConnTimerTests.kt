package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.sched.loopPort
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.time.WakeSink
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class ConnTimerTests {
    private val ms = 1_000_000L
    private val api = StubQuicheApi()
    private val port = loopPort(FakePoller(), { Nanos(0L) })
    private val timer = ConnTimer(QuicheConnRef(api, QuicheConn(1L)), port, WakeSink())
    private var fired = 0
    private val fire = Runnable { fired++ }

    @Test
    fun theDeadlineIsTheEarlierOfQuichesTimeoutAndWhatWasOffered() {
        api.connTimeout = 10.milliseconds
        timer.sink.offer(Nanos(4 * ms))
        timer.rearm(Nanos(0), fire)
        assertEquals(NextDue.at(4 * ms), port.nextDue(Nanos(0)))
    }

    @Test
    fun aDeadlineThatIsAlreadyEarlierIsKept() {
        api.connTimeout = 5.milliseconds
        timer.rearm(Nanos(0), fire)
        api.connTimeout = 9.milliseconds
        timer.rearm(Nanos(0), fire)
        port.fireDue(Nanos(5 * ms))
        assertEquals(1, fired)
        assertEquals(NextDue.None, port.nextDue(Nanos(5 * ms)))
    }

    @Test
    fun nothingToWaitForArmsNothingAndExpiryRunsQuichesTimeout() {
        timer.rearm(Nanos(0), fire)
        assertEquals(NextDue.None, port.nextDue(Nanos(0)))
        timer.expire()
        assertEquals(1, api.onTimeoutCount)
    }

    @Test
    fun aNudgeAsksQuicheForThePtoProbesNow() {
        timer.nudge()
        assertEquals(1, api.probeNowCount)
    }
}
