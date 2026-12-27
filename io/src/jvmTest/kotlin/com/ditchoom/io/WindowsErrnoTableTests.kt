@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The Windows table reads whatever words it is given: German ones here, on every host, beside the real English run on Windows. */
class WindowsErrnoTableTests {
    private fun german(winsock: Int): String =
        when (winsock) {
            10024 -> "Es sind zu viele Sockets geoeffnet.\r\n"
            10055 -> "Ein Socketvorgang konnte nicht ausgefuehrt werden, da dem System Pufferspeicher fehlte.\r\n"
            10061 -> "Es konnte keine Verbindung hergestellt werden, da der Zielcomputer die Verbindung verweigerte."
            else -> "Winsock-Fehler $winsock"
        }

    @Test
    fun germanWordsForTooManySocketsAndRefusedMapToTheirErrnos() {
        val table = assertIs<JdkErrnoTable.Built>(WindowsErrnoTable.build(::german))
        assertEquals(JdkErrnoTable.EMFILE, table.errnoOf("Es sind zu viele Sockets geoeffnet"))
        assertEquals(JdkErrnoTable.EMFILE, table.errnoOf("Es sind zu viele Sockets geoeffnet: bind"))
        assertEquals(
            JdkErrnoTable.ECONNREFUSED,
            table.errnoOf("Es konnte keine Verbindung hergestellt werden, da der Zielcomputer die Verbindung verweigerte: connect"),
        )
        assertEquals(
            JdkErrnoTable.ENOBUFS,
            table.errnoOf("Ein Socketvorgang konnte nicht ausgefuehrt werden, da dem System Pufferspeicher fehlte"),
        )
        assertEquals(JdkErrnoTable.NO_ERRNO, table.errnoOf("Connection refused: connect"))
    }

    @Test
    fun theJdksTrimmingDropsTheLineBreakAndTheFullStop() {
        assertEquals("Connection refused", WindowsErrnoTable.trimmed("Connection refused.\r\n"))
        assertEquals("ab", WindowsErrnoTable.trimmed("ab"))
    }

    @Test
    fun aMissingTextMakesTheTableUnavailableNamingTheError() {
        val table = assertIs<JdkErrnoTable.Unavailable>(WindowsErrnoTable.build { if (it == 10054) null else "x $it" })
        assertEquals("FormatMessageW(10054) wrote no text", table.reason)
    }
}
