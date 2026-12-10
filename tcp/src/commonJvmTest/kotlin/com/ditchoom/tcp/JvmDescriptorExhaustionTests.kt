package com.ditchoom.tcp

import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.DescriptorExhaustion
import com.ditchoom.transport.DescriptorLimit
import com.ditchoom.transport.DescriptorTable
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import java.net.SocketException as JdkSocketException

/**
 * The JDK reports a full descriptor table as strerror's phrase in a `SocketException` (`SocketChannel.open`,
 * `ServerSocketChannel.accept`) or an `IOException`. [wrapJvmException] names it, with the process's limit, instead of
 * an opaque [SocketIOException].
 */
class JvmDescriptorExhaustionTests {
    @Test
    fun aProcessTableFullNamesTheProcessAndItsLimit() {
        val mapped = wrapJvmException(JdkSocketException("Too many open files"))
        val exhaustion = exhaustionOf(mapped)
        assertEquals(DescriptorTable.Process, exhaustion.table)
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) {
            val soft = assertIs<DescriptorLimit.Soft>(exhaustion.limit, "a Unix JDK reads RLIMIT_NOFILE without a descriptor")
            assertTrue(soft.descriptors > 0)
        }
    }

    @Test
    fun aSystemTableFullNamesTheSystem() {
        assertEquals(DescriptorTable.System, exhaustionOf(wrapJvmException(IOException("Too many open files in system"))).table)
    }

    @Test
    fun anAcceptRefusalWrappedInACauseIsStillNamed() {
        val mapped = wrapJvmException(IOException("accept failed", JdkSocketException("Too many open files")))
        assertEquals(DescriptorTable.Process, exhaustionOf(mapped).table)
    }

    private fun exhaustionOf(mapped: SocketException): DescriptorExhaustion {
        val other = assertIs<SocketConnectionException.Other>(mapped, "$mapped")
        return assertIs<ConnectionFailureReason.DescriptorsExhausted>(other.reason).exhaustion
    }
}
