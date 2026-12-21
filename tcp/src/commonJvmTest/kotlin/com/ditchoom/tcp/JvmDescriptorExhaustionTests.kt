package com.ditchoom.tcp

import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.JdkErrnoTable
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
        val mapped = wrapJvmException(JdkSocketException("Too many open files"), WhileDialing.Not(SocketOperation.Read))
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
            exhaustionOf(wrapJvmException(IOException("Too many open files in system"), WhileDialing.Not(SocketOperation.Read))).table,
        )
    }

    @Test
    fun anAcceptRefusalWrappedInACauseIsStillNamed() {
        val mapped =
            wrapJvmException(
                IOException("accept failed", JdkSocketException("Too many open files")),
                WhileDialing.Not(SocketOperation.Read),
            )
        assertEquals(DescriptorTable.Process, exhaustionOf(mapped).table)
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
