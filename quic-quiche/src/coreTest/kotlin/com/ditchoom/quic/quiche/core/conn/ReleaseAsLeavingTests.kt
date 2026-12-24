package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.PinAnswer
import com.ditchoom.quic.quiche.QuicheClockPin
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * A connection its endpoint let go of is freed once, whoever is inside last and whatever its last work threw. One thread: what
 * another thread does as a caller leaves runs where the caller unpins libquiche's clock, after it left and before it asks to free.
 */
class ReleaseAsLeavingTests {
    private var asCallerLeft: () -> Unit = {}
    private val pin =
        object : QuicheClockPin {
            override fun pinMonotonic(nanos: Long): PinAnswer = PinAnswer.Pinned

            override fun unpin() = asCallerLeft().also { asCallerLeft = {} }
        }
    private val rig =
        ConnRig(
            clock = VirtualClock(Nanos(1L), ClockBase.Libquiche),
            time = QuicheTime.Pinned(pin),
            lanes =
                CallerLanes.Of(
                    FixedPool(1) { CallerSend(it, SendBatch(nativeBytes(1_500), BatchLimits(1, 1_500), lane = it + 1)) },
                ),
        )
    private var freed = 0

    private fun work(run: () -> Unit) =
        object : ConnWork() {
            override fun run(inside: Inside) = run()

            override fun gone(end: ConnEnd) {
                told += end
            }
        }

    private val told = ArrayList<ConnEnd>()

    private fun release() = rig.conn.release(Runnable { freed++ })

    private class Planted : Error()

    @Test
    fun theLoopsLateServeOfAConnectionLetGoOfFreesIt() {
        rig.pass()
        // The connection leaves its routes while the caller is inside; a serve asked for before still runs, as the caller is out.
        asCallerLeft = { rig.conn.touchedByLoop() }
        rig.conn.submit(work(::release), CallerPlace.MayEnter)
        assertEquals(1, freed, "frees")
        assertEquals(1, rig.sink.releases, "releases told")
    }

    @Test
    fun anErrorFromWorkThatCameAsTheCallerLeftDoesNotKeepTheConnection() {
        rig.pass()
        asCallerLeft = {
            rig.conn.submit(work { throw Planted() })
            rig.conn.submit(work { })
        }
        assertFailsWith<Planted> { rig.conn.submit(work(::release), CallerPlace.MayEnter) }
        assertEquals(1, freed, "frees")
        assertEquals<List<ConnEnd>>(listOf(ConnEnd.Released), told, "the work behind it is told of the end")
        assertIs<CallerSend>(rig.socket.takeLane(), "the caller's lane is back").also(rig.socket::returnLane)
    }

    @Test
    fun anErrorFromWorkTheLoopHoldsAtTheReleaseDoesNotKeepTheConnection() {
        rig.pass()
        rig.conn.submitFromLoop(work { throw Planted() })
        assertFailsWith<Planted> { release() }
        assertEquals(1, freed, "frees")
        assertEquals(1, rig.sink.releases, "releases told")
    }
}
