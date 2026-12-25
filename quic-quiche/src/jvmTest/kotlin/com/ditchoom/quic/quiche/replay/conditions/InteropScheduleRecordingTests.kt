package com.ditchoom.quic.quiche.replay.conditions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds

/** The schedule as the one recording format: what the converter writes reads back as the same schedule, and what is committed is that. */
class InteropScheduleRecordingTests {
    private val commit = "0123456789abcdef0123456789abcdef01234567"

    private fun v1(name: String): InteropSchedule =
        InteropCellReplay.parseText(
            InteropScheduleRecordingTests::class.java
                .getResourceAsStream("/interop-sim/v1/$name.isched")!!
                .use { it.readBytes().decodeToString() },
        )

    private fun same(
        a: InteropSchedule,
        b: InteropSchedule,
    ) {
        assertEquals(a.cell, b.cell)
        assertEquals(a.runnerResult, b.runnerResult)
        assertEquals(a.source, b.source)
        assertEquals(a.ours, b.ours)
        assertEquals(a.connections.map { it.ordinal }, b.connections.map { it.ordinal })
        for (i in a.connections.indices) assertEquals(a.connections[i].datagrams, b.connections[i].datagrams, "connection ${i + 1}")
    }

    @Test
    fun theCommittedCellConvertsAndReadsBackAsTheSameSchedule() {
        val text = v1("our-server-quiche-handshakeloss")
        val file = InteropScheduleRecording.write(text, commit, "00".repeat(32))
        assertTrue(file.decodeToString(0, 80).startsWith("socket-recording v10 SYNTHETIC test tools only, no user data"))
        same(text, InteropScheduleRecording.read(file))
        // Writing is a function of the schedule: the same bytes twice.
        assertTrue(file.contentEquals(InteropScheduleRecording.write(text, commit, "00".repeat(32))))
    }

    @Test
    fun theCommittedRecordingIsTheSchedulesOfTheTextItWasMadeFrom() {
        same(v1("our-server-quiche-handshakeloss"), InteropCellReplay.resource("our-server-quiche-handshakeloss"))
    }

    @Test
    fun aCorruptedDatagramAndAnEmptySourceComeBack() {
        val schedule =
            InteropSchedule(
                "our-client/quiche/handshakecorruption",
                "succeeded",
                "",
                Side.Client,
                listOf(
                    ScheduledConnection(
                        1,
                        listOf(
                            ScheduledDatagram(Side.Client, 1, 0.microseconds, 1200, "I", ScriptedFate.Corrupted(900.microseconds, 100, 3)),
                            ScheduledDatagram(Side.Server, 1, 500.microseconds, 1200, "I,H", ScriptedFate.Dropped),
                            ScheduledDatagram(Side.Client, 2, 700.microseconds, 40, "1", ScriptedFate.Delivered(15_000.microseconds)),
                        ),
                    ),
                ),
            )
        same(schedule, InteropScheduleRecording.read(InteropScheduleRecording.write(schedule, commit, "ab".repeat(32))))
    }

    @Test
    fun aRecordingWithAChangedByteIsRefused() {
        val file = InteropScheduleRecording.write(v1("our-server-quiche-handshakeloss"), commit, "00".repeat(32)).copyOf()
        file[file.size / 2] = (file[file.size / 2].toInt() xor 1).toByte()
        assertFailsWith<AssertionError> { InteropScheduleRecording.read(file) }
    }
}
