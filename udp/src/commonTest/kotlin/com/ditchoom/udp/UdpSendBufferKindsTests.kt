package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.testkit.edge.MemoryKind
import com.ditchoom.io.testkit.edge.PayloadKind
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A send takes any [ReadBuffer], whatever memory backs it: the same caller code runs on every platform.
 * Each test sends one kind of buffer to a loopback peer and checks the bytes that arrive and where the
 * caller's position is afterwards (the same on every platform: the send is a view, it consumes nothing).
 */
@OptIn(ExperimentalDatagramApi::class)
class UdpSendBufferKindsTests {
    private val opened = mutableListOf<AnyPeerDatagramChannel>()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private fun filled(
        factory: BufferFactory,
        text: String,
    ): ReadBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = factory.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer
    }

    private fun kindTest(body: suspend (AnyPeerDatagramChannel, AnyPeerDatagramChannel) -> Unit) =
        runTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withTimeout(20_000) {
                    val a =
                        UdpSocket
                            .bind(
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                                bufferFactory = datagramMemory(),
                            ).also { opened.add(it) }
                    val b =
                        UdpSocket
                            .bind(
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                                bufferFactory = datagramMemory(),
                            ).also { opened.add(it) }
                    body(a, b)
                }
            }
        }

    private suspend fun AnyPeerDatagramChannel.arrived(): String {
        val d = assertIs<CopiedReceive.Received>(receiveCopied()).datagram
        return d.payload.readText(d.payload.remaining())
    }

    private suspend fun sendAndCheck(
        buffer: ReadBuffer,
        expected: String,
        to: AnyPeerDatagramChannel,
        from: AnyPeerDatagramChannel,
    ) {
        val before = buffer.position()
        val remaining = buffer.remaining()
        from.send(to.localAddress, buffer)
        assertEquals(before, buffer.position(), "send must leave the caller's position where it was")
        assertEquals(remaining, buffer.remaining())
        assertEquals(expected, to.arrived())
    }

    @Test
    fun nativeMemoryBufferSends() = kindTest { a, b -> sendAndCheck(filled(BufferFactory.deterministic(), "native"), "native", b, a) }

    @Test
    fun defaultFactoryBufferSends() = kindTest { a, b -> sendAndCheck(filled(BufferFactory.Default, "default"), "default", b, a) }

    @Test
    fun gcHeapBufferSends() = kindTest { a, b -> sendAndCheck(filled(BufferFactory.managed(), "heap"), "heap", b, a) }

    @Test
    fun heapBufferWithAdvancedPositionAndLimitSendsOnlyTheWindow() =
        kindTest { a, b ->
            val buffer = filled(BufferFactory.managed(), "xxwindowyy")
            buffer.position(2)
            buffer.setLimit(8)
            sendAndCheck(buffer, "window", b, a)
        }

    @Test
    fun heapSliceSendsItsWindow() =
        kindTest { a, b ->
            val whole = filled(BufferFactory.managed(), "xxsliceyy")
            whole.position(2)
            whole.setLimit(7)
            sendAndCheck(whole.slice(), "slice", b, a)
        }

    /** What each datagram is received into, and what is sent, in every combination; closed, a pool given for the receives is full again. */
    @Test
    fun everyPayloadArrivesOnWhateverMemoryItIsReceivedInto() =
        runTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                for (kind in MemoryKind.entries) {
                    val memory = kind.memory()
                    val ends =
                        List(2) { UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = memory.factory) }
                    try {
                        val (a, b) = ends
                        for (payload in PayloadKind.entries) {
                            val text = "$payload received into $kind"
                            payload.lend(text.encodeToByteArray()) { withTimeout(20_000) { sendAndCheck(it, text, b, a) } }
                        }
                    } finally {
                        ends.forEach { it.close() }
                    }
                    memory.assertHome()
                }
            }
        }

    @Test
    fun manyHeapSendsInARowAllArrive() =
        kindTest { a, b ->
            repeat(50) { sendAndCheck(filled(BufferFactory.managed(), "n$it"), "n$it", b, a) }
        }
}
