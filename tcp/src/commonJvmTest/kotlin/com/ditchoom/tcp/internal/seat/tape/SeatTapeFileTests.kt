@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What the committed tapes are as files: the one recording format, labelled synthetic, made of loopback traffic and nothing else. */
class SeatTapeFileTests {
    private fun bytes(
        platform: String,
        name: String,
    ): ByteArray = SeatTapeFileTests::class.java.getResourceAsStream("/seat-tapes/$platform/$name.rec")!!.use { it.readBytes() }

    /** Their calls changed when a read after a chunk that emptied the socket stopped asking for nothing; the others stay as files of the older format. */
    private val recordedAgain = listOf(SeatScenarios.resetAfterData, SeatScenarios.halfCloseByPeer)

    @Test
    fun everyTapeIsASyntheticFileOfItsFormatWithItsProvenance() {
        for (platform in SeatTapes.platforms) {
            for (scenario in SeatScenarios.all) {
                val file = bytes(platform, scenario.name)
                val head = file.copyOf(minOf(file.size, 600)).decodeToString().lines()
                val version = if (scenario in recordedAgain) 10 else 5
                assertEquals("socket-recording v$version SYNTHETIC test tools only, no user data", head[0])
                assertEquals("began unknown", head[1])
                assertEquals("case seat-tape ${scenario.name}/$platform", head[2])
                assertTrue(head[3].startsWith("tool socket-seat-tape v1 commit "), head[3])
                assertEquals("plays-at seat-channel", head[5])
                assertEquals("connection seat/1 unknown", head.first { it.startsWith("connection ") })
            }
        }
    }

    @Test
    fun aTapeWithAChangedByteIsRefused() {
        val file = bytes("macos", "would-block-then-wake").copyOf()
        file[file.size / 2] = (file[file.size / 2].toInt() xor 1).toByte()
        assertFailsWith<TapeRefused> { SeatTapeFile.read(file) }
    }

    @Test
    fun aFailureATapeHasNoWordForIsRefusedWhenRecording() {
        assertFailsWith<TapeRefused> {
            TapeFault.of(
                com.ditchoom.transport.TransportException(com.ditchoom.transport.ClosedFault.LoopStopped),
            )
        }
    }
}
