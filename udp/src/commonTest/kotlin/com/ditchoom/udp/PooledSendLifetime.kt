package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The send-side pooled-buffer lifetime contract (#277): sending a payload allocated from a [BufferPool]
 * must not take a reference the send path never gives back. If it does, the chunk's refcount never
 * reaches zero, `freeNativeMemory()` does not return it to the pool, and **one send permanently removes
 * one chunk from the pool** — invisible to a caller watching only its own handles, since a
 * `PooledBuffer` reports itself freed either way.
 *
 * The body lives here rather than in a platform suite because the invariant is platform-neutral and the
 * JVM/Node regression it guards is not: JVM/NIO and Node used to stage the send through
 * `ReadBuffer.slice()`, whose pooled form is a reference-holding `TrackedSlice`; Linux and Apple always
 * resolved `nativeAddress + position()` and took no reference. Each platform's real-socket suite calls
 * this with its own runner (`runBlocking` / `GlobalScope.promise`), the same split the conformance
 * suites use.
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun assertSendReturnsPooledChunkToPool() {
    // Seeded from native memory (not the module's default factory: that is itself a pool, and a pool built over a pool is that
    // pool), so the pool hands out native memory and the send path stays the no-copy one this test is about.
    val pool = BufferPool(maxPoolSize = 16, defaultBufferSize = (8 * 1024).bytes, factory = BufferFactory.deterministic())

    // Control: acquire and release WITHOUT sending. Establishes that this pool recycles at all, so a
    // failure below is attributable to the send and not to the pool or the release call.
    val control = pool.allocate(64.bytes, ByteOrder.BIG_ENDIAN)
    control.writeText("hello")
    control.resetForRead()
    control.freeNativeMemory()
    assertEquals(1, pool.stats().currentPoolSize, "control: an unsent buffer must return to the pool")

    val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
    val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
    try {
        // Subject: same allocate, same release — the only difference is that it was sent.
        val subject = pool.allocate(64.bytes, ByteOrder.BIG_ENDIAN)
        subject.writeText("hello")
        subject.resetForRead()
        val before = subject.remaining()

        sender.send(receiver.localAddress, subject)

        // The fix must not be "stop slicing and let the send consume the payload": the window the send
        // transmits has to be a view, so the caller's cursor is where it was and the bytes are intact.
        assertEquals(before, subject.remaining(), "send must not consume the caller's payload buffer")
        val received = withTimeout(5_000) { receiver.receiveCopied() }
        val datagram = assertIs<CopiedReceive.Received>(received).datagram
        val payload = datagram.payload
        assertEquals("hello", payload.readText(payload.remaining()))
        payload.freeNativeMemory()

        subject.freeNativeMemory()
        assertEquals(1, pool.stats().currentPoolSize, "a sent buffer must return to the pool too (#277)")
    } finally {
        // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
        runCatching { sender.close() }
        // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
        runCatching { receiver.close() }
    }
}
