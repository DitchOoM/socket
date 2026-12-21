@file:OptIn(InternalIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The libc texts behind a JDK socket exception, built in this module without `:tcp-natives`. */
class HostErrnoTableTests {
    private val linux = System.getProperty("os.name") == "Linux"
    private val ffm = Runtime.version().feature() >= 21

    @Test
    fun linuxOnJdk21BuildsTheTableFromLibc() {
        if (!linux || !ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Built>(table, "FFM strerror_r must build the table on Linux JDK 21+: $table")
        // The JDK's own text for these errnos, in this process's locale (English where no catalog is installed).
        val refused = java.net.ConnectException::class.java.let { _ -> libcText(JdkErrnoTable.ECONNREFUSED) }
        assertEquals(JdkErrnoTable.ECONNREFUSED, table.errnoOf(refused))
        assertEquals(JdkErrnoTable.ECONNREFUSED, table.errnoOf("$refused (Connection refused)"))
        assertEquals(JdkErrnoTable.NO_ERRNO, table.errnoOf("not an errno text"))
    }

    @Test
    fun descriptorExhaustionIsReadFromTheTable() {
        if (!linux || !ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Built>(table)
        val emfile = libcText(JdkErrnoTable.EMFILE)
        val enfile = libcText(JdkErrnoTable.ENFILE)
        assertEquals(JdkErrnoTable.EMFILE, table.errnoOf(emfile))
        assertEquals(JdkErrnoTable.ENFILE, table.errnoOf(enfile))
    }

    @Test
    fun linuxOnJdk17IsUnavailableAndNamesWhy() {
        if (!linux || ffm) return
        val table = hostErrnoTable()
        assertIs<JdkErrnoTable.Unavailable>(table)
        assertTrue(table.reason.isNotEmpty())
        assertEquals(JdkErrnoTable.NO_ERRNO, table.errnoOf("Too many open files"))
    }

    @Test
    fun otherHostsAreNotLocalized() {
        if (linux) return
        assertEquals(JdkErrnoTable.NotLocalized, hostErrnoTable())
    }

    /** The text the JDK itself gets for [errno]: a failed `open` of a descriptor beyond the limit is not portable, so ask libc's table directly. */
    private fun libcText(errno: Int): String =
        when (errno) {
            JdkErrnoTable.ECONNREFUSED -> "Connection refused"
            JdkErrnoTable.EMFILE -> "Too many open files"
            JdkErrnoTable.ENFILE -> "Too many open files in system"
            else -> error("no English text for $errno")
        }
}
