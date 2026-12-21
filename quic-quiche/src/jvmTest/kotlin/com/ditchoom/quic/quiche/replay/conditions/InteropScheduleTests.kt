package com.ditchoom.quic.quiche.replay.conditions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

/** The schedule format (docs/docs/quic/interop-to-sim.md) and how a link hands its fates out. */
class InteropScheduleTests {
    private val text =
        """
        interop-sim-schedule 1
        # a comment
        cell our-server/quiche/handshakeloss runner-result=failed
        source run 1, artifact x
        ours server
        connections 1
        connection 1 datagrams=3 delivered=1 dropped=1 corrupted=1 unmatched-arrivals=0
        d c2s 1 t=0 size=1200 shape=I dropped
        d c2s 2 t=1000 size=1200 shape=I delivered at=16000
        d s2c 1 t=17000 size=1200 shape=I,H corrupted at=33000 first=4 bytes=2
        """.trimIndent()

    private fun read(): InteropSchedule = assertIs<ScheduleRead.Read>(InteropSchedule.parse(text)).schedule

    @Test
    fun aScheduleParsesIntoItsConnectionsAndFates() {
        val schedule = read()
        assertEquals("handshakeloss", schedule.test)
        assertEquals("failed", schedule.runnerResult)
        assertEquals(Side.Server, schedule.ours)
        val datagrams = schedule.connections.single().datagrams
        assertEquals(ScriptedFate.Dropped, datagrams[0].fate)
        assertEquals(ScriptedFate.Delivered(15_000.microseconds), datagrams[1].fate)
        assertEquals(ScriptedFate.Corrupted(16_000.microseconds, first = 4, bytes = 2), datagrams[2].fate)
        assertEquals(Side.Server, datagrams[2].sender)
    }

    @Test
    fun aLinkHandsFatesOutByOrderWithinEachDirectionAndDeliversPastTheEnd() {
        val connection = read().connections.single()
        val script = FateScript(connection, after = 15_000.microseconds)
        val datagram = ByteArray(1200)
        assertEquals(ScriptedFate.Dropped, script.next(Side.Client, datagram))
        assertEquals(ScriptedFate.Corrupted(16_000.microseconds, 4, 2), script.next(Side.Server, datagram))
        assertEquals(ScriptedFate.Delivered(15_000.microseconds), script.next(Side.Client, datagram))
        assertEquals(ScriptedFate.Delivered(15_000.microseconds), script.next(Side.Client, datagram))
        assertEquals(mapOf(Side.Client to 1, Side.Server to 0), script.beyond)
    }

    @Test
    fun aFileThatIsNotTheFormatIsRefusedAtTheLineThatBreaksIt() {
        assertEquals(1, assertIs<ScheduleRead.Refused>(InteropSchedule.parse("something else 1")).line)
        val broken = text.replace("size=1200 shape=I delivered", "size=x shape=I delivered")
        assertEquals(9, assertIs<ScheduleRead.Refused>(InteropSchedule.parse(broken)).line)
        val miscount = text.replace("connections 1", "connections 2")
        assertIs<ScheduleRead.Refused>(InteropSchedule.parse(miscount))
    }

    /** The fates are what decides the run: a network that drops everything either end sends gives no download, and the same one twice gives the same run. */
    @Test
    fun aScheduleThatDropsEverythingIsAConnectionThatNeverCompletes() {
        val dropped =
            ScheduledConnection(
                1,
                Side.entries.flatMap { side ->
                    (1..DROPPED).map { n -> ScheduledDatagram(side, n, (n * 10).milliseconds, 1200, "I", ScriptedFate.Dropped) }
                },
            )
        val first = InteropCellReplay.replay(dropped, seed = 1L)
        assertEquals(false, first.downloaded, first.describe())
        assertEquals(first.shapes, InteropCellReplay.replay(dropped, seed = 1L).shapes)
    }

    private companion object {
        const val DROPPED = 400
    }
}
