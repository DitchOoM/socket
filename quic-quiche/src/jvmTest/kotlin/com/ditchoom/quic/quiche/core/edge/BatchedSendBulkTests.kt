@file:OptIn(InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.QnetDatagramEngine
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bulk over the live send path, byte for byte, with the client's datagrams handed to the kernel batched: over a link
 * that loses and reorders them, over a kernel that refuses the batched call itself (the socket falls back to one
 * datagram per call and keeps every datagram), and over both at once. The impairment sits below the batching, on
 * the calls the socket makes, so a batched call still goes out batched around a lost or reordered datagram.
 */
class BatchedSendBulkTests {
    private val opened = ArrayList<LoopSet>()

    @AfterTest
    fun closeLoops() = opened.forEach { it.close() }

    @Test
    fun bulkArrivesWholeOverALinkThatLosesAndReordersBatchedSends() = bulk(Impaired.LossAndReorder, Calls.Batched)

    @Test
    fun bulkArrivesWholeWhenTheKernelRefusesTheBatchedCall() = bulk(Impaired.None, Calls.Refused)

    @Test
    fun bulkArrivesWholeOverALossyReorderingLinkWhenTheKernelRefusesTheBatchedCall() = bulk(Impaired.LossAndReorder, Calls.Refused)

    private enum class Impaired { None, LossAndReorder }

    private enum class Calls { Batched, Refused }

    private fun bulk(
        impaired: Impaired,
        calls: Calls,
    ) = recordedBlocking {
        assumeNativeStack()
        val real = (testNetStack as NetStack.Native)
        val link = Kernel(impaired, calls)
        val loops =
            LoopSet(
                1,
                stack = NetStack.Native(ImpairedShim(real.shim, link), real.waits),
                links = impairedLinks(link),
            ).also { opened.add(it) }
        withCoreEchoServer { server ->
            val client = connectCore(server.port, loops = loops)
            try {
                val payload = Random(BULK_SEED).nextBytes(BULK)
                assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "$impaired, $calls: the echo")
            } finally {
                client.connection.close(QuicError.NoError)
            }
        }
        when (calls) {
            Calls.Batched -> assertTrue(link.batchedTaken.get() > BULK / DATAGRAM, "$impaired: the bulk went out in batched calls")
            Calls.Refused -> {
                assertEquals(1, link.batchedCalls.get(), "$impaired: one batched call, refused, then one datagram per call")
                assertTrue(link.loneTaken.get() > BULK / DATAGRAM, "$impaired: the bulk went out one datagram per call")
            }
        }
        when (impaired) {
            Impaired.None -> Unit
            Impaired.LossAndReorder ->
                assertTrue(link.dropped.get() > 0 && link.swapped.get() > 0, "$impaired: ${link.dropped} lost, ${link.swapped} reordered")
        }
    }

    /** Impairs the client's send calls, whichever lane makes them: the shim's (direct lane) or the engine's qnet calls (link lane). */
    private fun impairedLinks(kernel: Kernel): () -> NativeLinks =
        {
            val real = nativeLinks()
            if (real !is NativeLinks.Engine) {
                real
            } else {
                val engine = QnetDatagramEngine(ImpairedCalls(qnetCallsOfThisRuntime(), kernel))
                NativeLinks.Engine(engine, real.probe, real.watch, real.clients)
            }
        }

    private class ImpairedShim(
        private val real: NetShim,
        private val kernel: Kernel,
    ) : NetShim by real {
        override fun udpSend(
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long = kernel.send(real::udpSend, fd, family, mode, base, stride, records, count, segments)
    }

    private class ImpairedCalls(
        private val real: QnetCalls,
        private val kernel: Kernel,
    ) : QnetCalls by real {
        override fun udpSend(
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long = kernel.send(real::udpSend, fd, family, mode, base, stride, records, count, segments)
    }

    private fun interface RealSend {
        fun send(
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long
    }

    /**
     * The client's kernel as seen through its send calls: [calls] says whether a batched call is refused (ENOSYS, as a
     * seccomp filter or a kernel without `sendmmsg` answers); [impaired] drops every [DROP_EVERY]th datagram handed
     * to it and sends every [SWAP_EVERY]th one after the datagram behind it. Batched runs between them stay batched.
     */
    private class Kernel(
        private val impaired: Impaired,
        private val calls: Calls,
    ) {
        val batchedCalls = AtomicInteger()
        val batchedTaken = AtomicInteger()
        val loneTaken = AtomicInteger()
        val dropped = AtomicInteger()
        val swapped = AtomicInteger()
        private val seen = AtomicInteger()

        fun send(
            real: RealSend,
            fd: Int,
            family: Int,
            mode: Int,
            base: Long,
            stride: Int,
            records: Long,
            count: Int,
            segments: Int,
        ): Long {
            val batched = (mode and IO_MODE_MASK) != ONE_BY_ONE
            // A datagram sent alone keeps the mode word's source bits: the socket is connected or it is not, whatever the run.
            val alone = (mode and IO_MODE_MASK.inv()) or ONE_BY_ONE
            if (batched) {
                batchedCalls.incrementAndGet()
                if (calls == Calls.Refused) return SocketRefusal.ENoSys.code.toLong() shl CODE_SHIFT
            }
            val taken = if (batched) batchedTaken else loneTaken

            fun run(
                from: Int,
                n: Int,
                runMode: Int,
            ): Long {
                val result =
                    real.send(
                        fd,
                        family,
                        runMode,
                        base + from.toLong() * stride,
                        stride,
                        records + from.toLong() * NativeIo.SEND_RECORD,
                        n,
                        segments,
                    )
                taken.addAndGet((result and COUNT_MASK).toInt())
                return result
            }

            fun failed(
                result: Long,
                from: Int,
            ): Long = (from + (result and COUNT_MASK).toInt()).toLong() or (result and COUNT_MASK.inv())
            if (impaired == Impaired.None) return run(0, count, mode)
            var start = 0
            var i = 0
            while (i < count) {
                val n = seen.incrementAndGet()
                when {
                    n % DROP_EVERY == 0 -> {
                        if (i > start) run(start, i - start, mode).let { if (it ushr CODE_SHIFT != 0L) return failed(it, start) }
                        dropped.incrementAndGet()
                        i++
                        start = i
                    }
                    n % SWAP_EVERY == 0 && i + 1 < count -> {
                        if (i > start) run(start, i - start, mode).let { if (it ushr CODE_SHIFT != 0L) return failed(it, start) }
                        run(i + 1, 1, alone).let { if (it ushr CODE_SHIFT != 0L) return failed(it and COUNT_MASK.inv(), i) }
                        run(i, 1, alone).let { if (it ushr CODE_SHIFT != 0L) return failed(it, i) }
                        swapped.incrementAndGet()
                        seen.incrementAndGet()
                        i += 2
                        start = i
                    }
                    else -> i++
                }
            }
            if (count > start) return failed(run(start, count - start, mode), start)
            return count.toLong()
        }
    }

    private companion object {
        const val BULK = 2 shl 20
        const val BULK_SEED = 71L
        const val DATAGRAM = 1500
        const val ONE_BY_ONE = 0
        const val IO_MODE_MASK = 0xff
        const val CODE_SHIFT = 32
        const val COUNT_MASK = 0xFFFF_FFFFL
        const val DROP_EVERY = 41
        const val SWAP_EVERY = 29
    }
}
