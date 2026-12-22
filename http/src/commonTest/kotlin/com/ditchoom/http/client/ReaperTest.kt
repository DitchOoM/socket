@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.client.ClientRig.Companion.A
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * What closes idle connections keeps a timer only while one is idle: a client with none, or with only busy ones, wakes nobody. Counted
 * with the silence limit off: the call's own watch keeps its timer while a call waits.
 */
class ReaperTest {
    private val idle = PoolLimits.Default.idleFor

    @Test
    fun aBusyHttp11ConnectionKeepsNoTimerAndAnIdleOneIsClosedInTime() =
        runTest {
            val o = Origin(settings = { it.withSilence(Silence.Off) })
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("one"))
            assertEquals("one", first.await().value())
            assertEquals(1, o.clock.sleepsKept.size, "one connection is idle")
            val second = async { o.get("/b") }
            runCurrent()
            o.clock.advance(5.minutes.inWholeNanoseconds)
            assertEquals(emptyList(), o.clock.sleepsKept, "it is busy: nothing to close")
            link.feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
            assertEquals(1, o.clock.sleepsKept.size, "idle again")
            o.clock.advance(idle.inWholeNanoseconds)
            assertTrue(link.isEnded)
            assertEquals(emptyList(), o.clock.sleepsKept, "no connection is left")
        }

    /** The answer comes just as the timer has seen that nothing is idle, and before it says that it ends. */
    @Test
    fun anHttp11ConnectionThatBecomesIdleAsTheTimerEndsIsClosedInTimeToo() =
        runTest {
            var atRest: () -> Unit = {}
            val o = Origin(pause = { if (it == Pool.BEFORE_REAPER_RESTS) atRest() }, settings = { it.withSilence(Silence.Off) })
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("one"))
            first.await().value()
            val second = async { o.get("/b") }
            runCurrent()
            var rested = 0
            atRest = {
                rested++
                atRest = {}
                link.feed(Origin.ok("two"))
            }
            o.clock.advance(idle.inWholeNanoseconds)
            assertEquals("two", second.await().value())
            assertEquals(1, rested, "the order this test is about came up")
            assertFalse(link.isEnded)
            o.clock.advance(idle.inWholeNanoseconds)
            assertTrue(link.isEnded, "it was idle for as long as the pool keeps one")
        }

    @Test
    fun aBusySharedConnectionKeepsNoTimerAndAnIdleOneSaysGoodbyeInTime() =
        runTest {
            val rig = ClientRig(settings = { it.withSilence(Silence.Off) })
            val first = async { rig.http.get("$A/x", Bodies.Discard) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, 200, end = true)
            runCurrent()
            first.await().success()
            val before = rig.clock.sleepsKept.size
            val second = async { rig.http.get("$A/x", Bodies.Discard) }
            runCurrent()
            pass(rig, 5.minutes)
            assertEquals(before - 1, rig.clock.sleepsKept.size, "it is busy: the timer for idle ones is gone")
            peer.head(3, 200, end = true)
            runCurrent()
            second.await().success()
            pass(rig, idle)
            assertEquals(1, peer.wrote(GOAWAY).size, "idle for as long as the pool keeps one")
            rig.cut()
        }

    @Test
    fun aSharedConnectionThatBecomesIdleAsTheTimerEndsSaysGoodbyeInTimeToo() =
        runTest {
            var atRest: () -> Unit = {}
            val rig = ClientRig(pause = { if (it == Pool.BEFORE_REAPER_RESTS) atRest() }, settings = { it.withSilence(Silence.Off) })
            val first = async { rig.http.get("$A/x", Bodies.Discard) }
            runCurrent()
            val peer = peer(rig, A)
            peer.head(1, 200, end = true)
            runCurrent()
            first.await().success()
            val second = async { rig.http.get("$A/x", Bodies.Discard) }
            runCurrent()
            var rested = 0
            atRest = {
                rested++
                atRest = {}
                peer.head(3, 200, end = true)
            }
            pass(rig, idle)
            second.await().success()
            assertEquals(1, rested, "the order this test is about came up")
            pass(rig, idle)
            assertEquals(1, peer.wrote(GOAWAY).size)
            rig.cut()
        }

    private companion object {
        const val GOAWAY = 7
    }
}
