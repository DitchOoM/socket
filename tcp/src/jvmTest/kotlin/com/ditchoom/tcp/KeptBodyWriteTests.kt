@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.TallySnapshot
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A body a machine kept from what it read ([Inlet.keep]) and links on (an echo, a proxy) is written from the memory it was read
 * into: no byte of it is copied, and it leaves in one gather with the header before it.
 */
class KeptBodyWriteTests {
    @Test
    fun aKeptBodyIsWrittenFromTheMemoryItWasReadInto() = echoed(header = 0)

    @Test
    fun aKeptBodyLeavesInOneGatherWithItsHeader() = echoed(header = 4)

    private fun echoed(header: Int) =
        runTestNoTimeSkipping {
            WriteCounting.enable()
            try {
                val config = TransportConfig.Default
                val server = PlatformTcpListener.allocate(config)
                val flow = server.bindLoopback()
                val serving =
                    CoroutineScope(Dispatchers.Default).launch {
                        flow.serveEach { peer ->
                            Session(KeptEcho(header), Limits.Default, Reconnect.Never).runOn(peer.asTestConnection().transport(config))
                        }
                    }
                val client = TcpConnection.allocate(config.withConnectTimeout(5.seconds))
                client.open(Dial("127.0.0.1", server.port()))
                val body = BufferFactory.Default.allocate(BODY.bytes)
                repeat(BODY) { body.writeByte(it.toByte()) }
                body.resetForRead()
                val before = counted()
                while (body.hasRemaining()) client.writeOrThrow(body, 5.seconds)
                var at = 0
                while (at < header + BODY) {
                    val got = client.readBuffer(5.seconds)
                    while (got.hasRemaining()) {
                        val expected = if (at < header) HEADER else (at - header).toByte()
                        assertEquals(expected, got.readByte(), "byte $at of the answer")
                        at++
                    }
                }
                val after = counted()
                assertEquals(0L, after.bytesCopied - before.bytesCopied, "bytes copied to write the kept body")
                assertEquals(0L, after.gathersSplit - before.gathersSplit, "gathers written buffer by buffer")
                client.close()
                server.close()
                serving.cancel()
            } finally {
                WriteCounting.disable()
            }
        }

    private fun counted(): TallySnapshot = WriteCounting.snapshots().getValue("jvm-seat")

    /** Keeps [BODY] bytes as one piece, then answers them behind a header of [header] bytes. */
    private class KeptEcho(
        private val header: Int,
    ) : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = KeptEchoMachine(header)

        override fun verdict(end: Failure): Failure = end
    }

    private class KeptEchoMachine(
        private val header: Int,
    ) : Machine {
        private val owed = ArrayDeque<ByteSegments>()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (input.bytes.remaining() >= BODY) owed.addLast(input.keep(BODY))
            return if (mark == Mark.Finished) Want.More else Want.atLeast(BODY.bytes)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (owed.isNotEmpty()) {
                repeat(header) { out.buffer().writeByte(HEADER) }
                check(out.link(owed.removeFirst(), Mark.None) == Put.Taken) { "the body was refused" }
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            while (owed.isNotEmpty()) owed.removeFirst().close()
        }
    }

    private companion object {
        /** More than the pump's staging buffer, so the body is linked by reference and never copied into it. */
        const val BODY = 32 * 1024
        const val HEADER: Byte = 0x55
    }
}
