@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A JDK socket exception's errno is read through the process's libc table; the English words are only the no-table fallback. */
class DescriptorErrnoByTableTests {
    private val translated =
        JdkErrnoTable.Built(
            arrayOf("Zu viele offene Dateien", "Zu viele offene Dateien im System", "Verbindungsaufbau abgelehnt"),
            intArrayOf(JdkErrnoTable.EMFILE, JdkErrnoTable.ENFILE, JdkErrnoTable.ECONNREFUSED),
        )

    @Test
    fun aTranslatedMessageNamesTheTableByErrno() {
        val process = assertIs<DescriptorErrno.Exhausted>(descriptorErrnoOf(SocketException("Zu viele offene Dateien"), translated))
        assertEquals(DescriptorTable.Process, process.exhaustion.table)
        val inSystem = SocketException("Zu viele offene Dateien im System (x)")
        val system = assertIs<DescriptorErrno.Exhausted>(descriptorErrnoOf(inSystem, translated))
        assertEquals(DescriptorTable.System, system.exhaustion.table)
    }

    @Test
    fun aCauseIsReadToo() {
        val wrapped = RuntimeException("open failed", SocketException("Zu viele offene Dateien"))
        assertIs<DescriptorErrno.Exhausted>(descriptorErrnoOf(wrapped, translated))
    }

    @Test
    fun aBuiltTableThatFindsAnotherErrnoDoesNotReadTheEnglishWords() {
        assertEquals(DescriptorErrno.Other, descriptorErrnoOf(SocketException("Verbindungsaufbau abgelehnt"), translated))
        // English words the table does not hold are not an errno of ours once the table is the authority.
        assertEquals(DescriptorErrno.Other, descriptorErrnoOf(SocketException("Too many open files"), translated))
    }

    @Test
    fun withoutATableTheEnglishWordsAreRead() {
        listOf(JdkErrnoTable.NotLocalized, JdkErrnoTable.Unavailable("no natives")).forEach { table ->
            val read = assertIs<DescriptorErrno.Exhausted>(descriptorErrnoOf(SocketException("Too many open files"), table))
            assertEquals(DescriptorTable.Process, read.exhaustion.table)
        }
    }
}
