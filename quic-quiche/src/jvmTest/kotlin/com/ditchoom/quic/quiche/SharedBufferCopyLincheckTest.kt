package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.transport.tls.ApplicationProtocol
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test

/**
 * A certificate, token or ticket is shared: handshake facts are handed to the app, racing connects share one remembered
 * token. Two readers copying one pooled buffer at once must each get all its bytes, the buffer's position must not move,
 * and the pool must have every run back.
 */
class SharedBufferCopyLincheckTest {
    private val pool =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 16.bytes, factory = BufferFactory.managed())
    private val shared: PlatformBuffer =
        pool.allocate(16.bytes).also {
            for (i in 0 until 10) it.writeByte(i.toByte())
            it.resetForRead()
            it.position(3)
        }

    private fun text(copy: ReadBuffer): String {
        val sb = StringBuilder()
        while (copy.remaining() > 0) sb.append(copy.readByte().toInt()).append(',')
        return sb.toString()
    }

    @Operation
    fun certificateCopy(): String = text((copiedLeaf(shared) as LeafCert.Copied).der)

    @Operation
    fun ticketCopy(): String = text(QuicSessionTicket.restore(shared, ApplicationProtocol("test")).serialized())

    @Validate
    fun validate() {
        check(shared.position() == 3) { "the shared buffer's position moved to ${shared.position()}" }
        shared.freeNativeMemory()
        val stats = pool.stats()
        check(stats.currentPoolSize.toLong() == stats.poolMisses) { "runs out: $stats" }
    }

    @Test
    fun twoCopiesOfOneSharedBufferEachSeeAllItsBytesAndLeaveItWhereItWas() {
        ModelCheckingOptions()
            .sequentialSpecification(SharedBufferCopySpec::class.java)
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(20))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))
            .check(this::class)
    }
}

class SharedBufferCopySpec {
    private val all = "3,4,5,6,7,8,9,"

    fun certificateCopy(): String = all

    fun ticketCopy(): String = all
}
