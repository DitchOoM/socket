@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.OffCaller
import com.ditchoom.io.askDescriptorLimit
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import java.net.SocketException as JdkSocketException

/**
 * The JDK reports a full descriptor table as strerror's phrase in a `TransportException` (`SocketChannel.open`,
 * `ServerSocketChannel.accept`) or an `IOException`. [wrapJvmException] names it, with the process's limit, instead of
 * an opaque [IoFault.Unmapped].
 */
class JvmDescriptorExhaustionTests {
    @Test
    fun aProcessTableFullNamesTheProcessAndItsLimit() {
        // The limit a failure names is the one read where a socket was opened; mapping itself asks the JDK for nothing.
        askDescriptorLimit(OffCaller.vouchedOwnThread())
        val mapped =
            wrapJvmException(
                JdkSocketException("Too many open files"),
                WhileDialing.Not(SocketOperation.Read),
                errnos = JdkErrnoTable.NotLocalized,
            )
        val exhaustion = exhaustionOf(mapped)
        assertEquals(DescriptorTable.Process, exhaustion.table)
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            val soft = assertIs<DescriptorLimit.Soft>(exhaustion.limit, "a Unix JDK reads RLIMIT_NOFILE without a descriptor")
            assertTrue(soft.descriptors > 0)
        }
    }

    @Test
    fun aSystemTableFullNamesTheSystem() {
        assertEquals(
            DescriptorTable.System,
            exhaustionOf(
                wrapJvmException(
                    IOException("Too many open files in system"),
                    WhileDialing.Not(SocketOperation.Read),
                    errnos = JdkErrnoTable.NotLocalized,
                ),
            ).table,
        )
    }

    @Test
    fun anAcceptRefusalWrappedInACauseIsStillNamed() {
        val mapped =
            wrapJvmException(
                IOException("accept failed", JdkSocketException("Too many open files")),
                WhileDialing.Not(SocketOperation.Read),
                errnos = JdkErrnoTable.NotLocalized,
            )
        assertEquals(DescriptorTable.Process, exhaustionOf(mapped).table)
    }

    /**
     * The same refusals worded in German, as glibc words them under de_DE with its catalog, found through a table of those words:
     * the errno is read from the table, not from English, so this holds on any host and in any locale of the test process.
     */
    @Test
    fun aTranslatedMessageIsNamedByTheTableAndNotByEnglishWords() {
        val german =
            JdkErrnoTable.Built(
                arrayOf("Zu viele offene Dateien", "Zu viele offene Dateien im System"),
                intArrayOf(JdkErrnoTable.EMFILE, JdkErrnoTable.ENFILE),
            )
        val read = WhileDialing.Not(SocketOperation.Read)
        assertEquals(
            DescriptorTable.Process,
            exhaustionOf(wrapJvmException(JdkSocketException("Zu viele offene Dateien"), read, errnos = german)).table,
        )
        assertEquals(
            DescriptorTable.System,
            exhaustionOf(wrapJvmException(IOException("Zu viele offene Dateien im System (accept failed)"), read, errnos = german)).table,
        )
    }

    @Test
    fun aCauseIsReadByErrnoWhereTheHostHasATable() {
        val table =
            JdkErrnoTable.Built(
                arrayOf("Zu viele offene Dateien", "Zu viele offene Dateien im System"),
                intArrayOf(JdkErrnoTable.EMFILE, JdkErrnoTable.ENFILE),
            )
        val mapped =
            wrapJvmException(
                IOException("accept failed", JdkSocketException("Zu viele offene Dateien")),
                WhileDialing.Not(SocketOperation.Read),
                errnos = table,
            )
        assertEquals(DescriptorTable.Process, exhaustionOf(mapped).table)
    }

    private fun exhaustionOf(mapped: TransportException): DescriptorExhaustion =
        assertIs<TransportFailure.Resource.DescriptorsExhausted>(mapped.failure, "$mapped").exhaustion
}
