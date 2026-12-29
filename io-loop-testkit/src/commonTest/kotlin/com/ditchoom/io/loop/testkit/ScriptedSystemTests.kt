@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.io.loop.testkit.script.Calls
import com.ditchoom.io.loop.testkit.script.Others
import com.ditchoom.io.loop.testkit.script.PeerBytes
import com.ditchoom.io.loop.testkit.script.ScriptOver
import com.ditchoom.io.loop.testkit.script.ScriptedPoller
import com.ditchoom.io.loop.testkit.script.ScriptedSystem
import com.ditchoom.io.loop.testkit.script.Waited
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The script does what it says: what the numbers of [com.ditchoom.io.loop.testkit.script.LoopScriptContract] stand on. */
class ScriptedSystemTests {
    private val system = ScriptedSystem(nanosACall = 10L)
    private val poller = ScriptedPoller(system)
    private val ready = ReadyTokens(8)

    private fun wait(until: NextDue = NextDue.None): WakeCause = poller.await(until, ready, system.now)

    private fun tokens(): List<Int> = List(ready.count) { ready.tokenAt(it) }

    @Test
    fun aReadTakesWhatIsThereAndThenNothing() {
        val socket = system.socket().also { it.mostPerRead = 5 }
        socket.arrive(8)
        assertEquals(listOf(5L, 3L, 0L), List(3) { socket.read(100) })
        assertEquals(Calls(reads = 3, emptyReads = 1), system.count())
    }

    @Test
    fun aWriteTakesWhatThereIsRoomFor() {
        val socket = system.socket().also { it.roomFor(6) }
        assertEquals(listOf(4L, 2L, 0L), List(3) { socket.write(4) })
        socket.makeRoom(4)
        assertEquals(4L, socket.write(4))
        assertEquals(Calls(writes = 4, fullWrites = 1), system.count())
    }

    @Test
    fun aWakeForNothingIsReportedOnceAndFindsNothing() {
        val socket = poller.socket()
        val _ = poller.add(socket.ref, 1)
        socket.wakeForNothing()
        assertEquals(WakeCause.Readable, wait())
        assertEquals(0L, socket.read(1))
        assertFailsWith<ScriptOver> { wait() }
    }

    @Test
    fun aFailureIsTheNextReadsAndIsReportedAsReadiness() {
        val socket = poller.socket()
        val _ = poller.add(socket.ref, 1)
        socket.failNextRead(IllegalStateException("reset"))
        assertEquals(WakeCause.Readable, wait())
        assertFailsWith<IllegalStateException> { socket.read(1) }
        assertEquals(0L, socket.read(1))
    }

    /** Who was reported goes behind who was not: with one report a wait, two ready sockets take turns. */
    @Test
    fun whoIsReadyLongestIsReportedFirst() {
        val one = ScriptedPoller(system, most = 1)
        val sockets = List(2) { one.socket() }
        sockets.forEachIndexed { token, socket ->
            val _ = one.add(socket.ref, token)
            socket.flood()
        }
        val order =
            List(4) {
                one.await(NextDue.None, ready, system.now)
                tokens().single()
            }
        assertEquals(listOf(0, 1, 0, 1), order)
    }

    @Test
    fun aSocketIsReportedForRoomOnlyWhereThatIsAskedFor() {
        val socket = poller.socket()
        val _ = poller.add(socket.ref, 1)
        assertEquals(WakeCause.Deadline, wait(NextDue.at(system.now.value)))
        val _ = poller.interest(1, WriteInterest.Wanted)
        assertEquals(WakeCause.Writable, wait())
        assertEquals(Calls(waits = 1, looks = 1, watches = 2), system.count())
    }

    @Test
    fun stepsComeOneAtATimeThenTheDeadlineAndThenTheScriptIsOver() {
        val steps = ArrayList<Int>()
        repeat(2) { step ->
            system.whenIdle {
                steps += step
                poller.wake()
            }
        }
        assertEquals(WakeCause.Woken, wait())
        assertEquals(listOf(0), steps)
        assertEquals(WakeCause.Woken, wait())
        assertEquals(WakeCause.Deadline, wait(NextDue.at(5_000)))
        assertEquals(Nanos(5_000), system.now)
        assertFailsWith<ScriptOver> { wait() }
    }

    /** From the news on: what the other socket got before, and after the socket had its turn, is not counted. */
    @Test
    fun whatOthersGotIsCountedFromTheNewsToTheTurn() {
        val (quiet, busy) = List(2) { system.socket() }
        busy.flood()
        busy.read(100)
        quiet.arrive(1)
        busy.read(30)
        busy.write(7)
        quiet.read(1)
        busy.read(100)
        quiet.arrive(1)
        busy.read(9)
        assertEquals(
            listOf(
                Waited.Served(Others(reads = 1, writes = 1, bytes = 37, turns = 0)),
                Waited.NeverServed(Others(reads = 1, writes = 0, bytes = 9, turns = 0)),
            ),
            system.waited(quiet),
        )
    }

    @Test
    fun framesSayTheirLengthWhereverAReadBegins() {
        val stream = ByteArray(20)
        val frames = PeerBytes.frames(8)
        for ((from, count) in listOf(0 to 3, 3 to 10, 13 to 7)) {
            frames.put(from.toLong(), count) { at, byte -> stream[from + at] = byte }
        }
        assertEquals(List(20) { if (it % 8 == 3) 8 else 0 }, stream.map { it.toInt() })
    }
}
