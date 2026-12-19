package com.ditchoom.quic.quiche.core.udp

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The buffer sizes asked of the operating system and what it granted, and the per-socket drop count. */
class SocketBuffersTests {
    @Test
    fun theDefaultsAreFourMebibytesToReceiveAndTwoToSend() {
        assertEquals(4 shl 20, SocketBuffers.Default.receiveBytes)
        assertEquals(2 shl 20, SocketBuffers.Default.sendBytes)
    }

    @Test
    fun dropsAreReadFromTheRowsOfTheSocketsPort() {
        val table =
            listOf(
                HEADER,
                "  91: 00000000:B7B8 00000000:0000 07 00000000:00000000 00:00000000 00000000  1000        0 52519 2 0000000000000000 831",
                "  92: 0100007F:1F90 00000000:0000 07 00000000:00000000 00:00000000 00000000  1000        0 52520 2 0000000000000000 7",
            )

        assertEquals(831L, dropsFor(table, port = 0xB7B8))
        assertEquals(7L, dropsFor(table, port = 0x1F90))
        assertEquals(0L, dropsFor(table, port = 1))
    }

    @Test
    fun aSocketsDropsAreTheSumOverBothTables() {
        val v4 = Files.createTempFile("udp", "")
        val v6 = Files.createTempFile("udp6", "")
        try {
            Files.write(v4, listOf(HEADER, "  1: 00000000:B7B8 00000000:0000 07 0:0 0:0 0 1000 0 1 2 0 5"))
            Files.write(
                v6,
                listOf(
                    HEADER,
                    "  1: 00000000000000000000000000000000:B7B8 00000000000000000000000000000000:0000 07 0:0 0:0 0 1000 0 1 2 0 826",
                ),
            )
            val report = SocketReport(Granted.Reported(granted()), localPort = 0xB7B8, tables = listOf(v4.toString(), v6.toString()))

            val drops = assertIs<SocketDrops.Counted>(report.drops())

            assertEquals(831L, drops.datagrams)
        } finally {
            Files.delete(v4)
            Files.delete(v6)
        }
    }

    @Test
    fun whereTheTablesDoNotExistTheCountIsNotAvailable() {
        val report = SocketReport(Granted.Reported(granted()), localPort = 1, tables = listOf("/nonexistent/udp"))

        assertEquals(SocketDrops.NotAvailable, report.drops())
    }

    private fun granted() = GrantedBuffers(SocketBuffers.Default, receiveBytes = 1, sendBytes = 1)

    private companion object {
        const val HEADER = "sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode ref pointer drops"
    }
}
