package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.write
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The TLS write path's own bytes, apart from the engine's crypto and the record buffer's memory: [TlsRecords.wrap] over
 * an engine that seals without allocating and a factory that hands back one buffer. The order across seal and send
 * (an uncontended [Mutex]) must cost nothing: the lock's bytes are gated at 0 against the same suspend call unlocked,
 * and the whole write at [WRAP_BYTES]. `jvmAllocationC1Test` runs this with C2 off as well.
 */
class TlsRecordsAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private suspend fun bytesPerRound(round: suspend () -> Unit): List<Long> {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().threadId()
        return List(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(id)
            round()
            threads.getThreadAllocatedBytes(id) - before
        }
    }

    @Test
    fun anUncontendedWriteOrderCostsNothing() =
        runBlocking {
            val mutex = Mutex()
            val sends = Sends()
            val unlocked = bytesPerRound { repeat(WRITES_PER_ROUND) { sends.send(it) } }
            val locked =
                bytesPerRound {
                    repeat(WRITES_PER_ROUND) {
                        mutex.lock()
                        try {
                            sends.send(it)
                        } finally {
                            mutex.unlock()
                        }
                    }
                }
            check(sends.count == 2L * (WARM_UP + ROUNDS) * WRITES_PER_ROUND)
            // What the lock adds to a send, never below 0: with C2 off both rounds allocate the send's own 40 B frame, and
            // under a JFR recording on Windows the unlocked one alone once did.
            assertEquals(
                0L,
                (locked.min() - unlocked.min()).coerceAtLeast(0) / WRITES_PER_ROUND,
                "bytes per round of $WRITES_PER_ROUND sends, unlocked $unlocked, locked $locked",
            )
        }

    @Test
    fun aSingleWritersSealAndSendStaysUnderItsCeiling() =
        runBlocking {
            val records =
                TlsRecords(
                    QuietEngine(),
                    { _, _ -> 0 },
                    { buffer, _ -> drain(buffer) },
                    OneBuffer(),
                    plaintextsOf(BufferFactory.managed()),
                    RECORD_ROOM,
                )
            val message = BufferFactory.managed().allocate(MESSAGE.bytes)
            val plain = message.unwrapFully() as BaseJvmBuffer
            var written = 0L
            val perRound =
                bytesPerRound {
                    repeat(WRITES_PER_ROUND) {
                        plain.position(0)
                        written += records.wrap(plain, Duration.INFINITE).count
                    }
                }
            assertEquals((WARM_UP + ROUNDS) * WRITES_PER_ROUND * MESSAGE.toLong(), written)
            val perWrite = perRound.min() / WRITES_PER_ROUND
            assertTrue(
                perWrite <= WRAP_BYTES,
                "bytes per one-record write $perWrite > $WRAP_BYTES; per round of $WRITES_PER_ROUND: $perRound",
            )
        }

    private fun drain(buffer: BaseJvmBuffer): Int {
        val n = buffer.remaining()
        buffer.position(buffer.limit())
        return n
    }

    /** Hands back the same heap buffer every time: the record buffer's own cost is the factory's, not the write path's. */
    private class OneBuffer : BufferFactory {
        private val delegate = BufferFactory.managed()
        private val one = delegate.allocate(QuietEngine.PACKET.bytes)

        override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = one.also { it.resetForWrite() }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.wrap(array, byteOrder)
    }

    /** Seals a whole [MESSAGE] into one record by copying it, answering with one reused result. */
    private class QuietEngine : SSLEngine() {
        private val sealed =
            SSLEngineResult(SSLEngineResult.Status.OK, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING, MESSAGE, PACKET)

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult {
            val src = srcs[offset]
            repeat(HEADER) { dst.put(0) }
            repeat(MESSAGE) { dst.put(src.get()) }
            return sealed
        }

        override fun getSession(): SSLSession = sizesOnly

        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult = error("not read here")

        override fun getDelegatedTask(): Runnable? = null

        override fun closeInbound() = Unit

        override fun isInboundDone(): Boolean = false

        override fun closeOutbound() = Unit

        override fun isOutboundDone(): Boolean = false

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun getEnabledCipherSuites(): Array<String> = emptyArray()

        override fun setEnabledCipherSuites(suites: Array<out String>) = Unit

        override fun getSupportedProtocols(): Array<String> = emptyArray()

        override fun getEnabledProtocols(): Array<String> = emptyArray()

        override fun setEnabledProtocols(protocols: Array<out String>) = Unit

        override fun beginHandshake() = Unit

        override fun getHandshakeStatus(): SSLEngineResult.HandshakeStatus = SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING

        override fun setUseClientMode(mode: Boolean) = Unit

        override fun getUseClientMode(): Boolean = true

        override fun setNeedClientAuth(need: Boolean) = Unit

        override fun getNeedClientAuth(): Boolean = false

        override fun setWantClientAuth(want: Boolean) = Unit

        override fun getWantClientAuth(): Boolean = false

        override fun setEnableSessionCreation(flag: Boolean) = Unit

        override fun getEnableSessionCreation(): Boolean = false

        companion object {
            const val HEADER = 5
            const val PACKET = HEADER + MESSAGE

            private val sizesOnly: SSLSession =
                Proxy.newProxyInstance(SSLSession::class.java.classLoader, arrayOf(SSLSession::class.java)) { proxy, method, args ->
                    when (method.name) {
                        "getPacketBufferSize" -> PACKET
                        "getApplicationBufferSize" -> PACKET
                        "equals" -> proxy === args[0]
                        "hashCode" -> System.identityHashCode(proxy)
                        else -> error("${method.name} is not used here")
                    }
                } as SSLSession
        }
    }

    private companion object {
        const val MESSAGE = 16
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val WRITES_PER_ROUND = 8_192

        /**
         * One write's bytes with no escape analysis (C1; C2 alone in a fresh JVM gets 80): the suspend frames of
         * [TlsRecords.wrap] and its record send, the record's counts, and the boxed count returned. C2's share depends on
         * what else the JVM compiled (216 B in the full jvmTest run), so the gate is the C1 figure on both lanes. A
         * ceiling to ratchet down, never up.
         */
        const val WRAP_BYTES = 256L
    }
}

/** A suspend call that never suspends, as an uncontended raw write does not: what the write order wraps. */
private class Sends {
    var count = 0L

    suspend fun send(i: Int) {
        if (i < 0) yield()
        count++
    }
}
