package com.ditchoom.socket

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.unwrapFully
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/**
 * [TlsRecords]' write side model checked over [SequencingEngine], which seals as an SSLEngine does: each record takes
 * the next sequence number, under the engine's own lock. Two writers (one of two records) and a close_notify race.
 * [Validate]: on the wire the sequence numbers run 0, 1, 2 … in order (what the peer's MAC check demands), each
 * write's records are together, and nothing follows close_notify.
 *
 * [UnorderedModel] is the control: it seals and sends with no order across the two, as the handler did before. It MUST
 * fail; if it passes, this check no longer reaches the race.
 */
abstract class TlsRecordsModel {
    protected val engine = SequencingEngine()

    /** Every raw write's bytes, in the order they reached the wire. */
    protected val wire = ConcurrentLinkedQueue<Byte>()

    protected suspend fun rawWrite(buffer: BaseJvmBuffer): Int {
        val from = buffer.byteBuffer
        val n = from.remaining()
        while (from.hasRemaining()) wire.add(from.get())
        return n
    }

    protected abstract suspend fun send(text: String)

    protected abstract suspend fun closeNotify()

    @Operation
    suspend fun writeOne() = send("a")

    /** Two records: [SequencingEngine] seals at most [SequencingEngine.RECORD] bytes into one. */
    @Operation
    suspend fun writeTwo() = send("bb")

    @Operation
    suspend fun close() = closeNotify()

    @Validate
    fun recordsLeaveInSealedOrder() {
        val records = wire.toList().chunked(2)
        records.forEachIndexed { i, (sequence, body) ->
            check(sequence.toInt() == i) { "out of order: the wire carries record $sequence where the peer expects $i: $records" }
            check(i == records.lastIndex || body != CLOSE_NOTIFY) { "a record went out after close_notify: $records" }
        }
        val bodies = records.map { it[1].toInt().toChar() }.filter { it == 'b' }
        if (bodies.size == 2) {
            val first = records.indexOfFirst { it[1] == 'b'.code.toByte() }
            check(records[first + 1][1] == 'b'.code.toByte()) { "a write's records were split by another's: $records" }
        }
    }

    protected fun plain(text: String): BaseJvmBuffer {
        val buffer = BufferFactory.Default.allocate(text.length)
        buffer.writeBytes(text.encodeToByteArray())
        buffer.resetForRead()
        return buffer.unwrapFully() as BaseJvmBuffer
    }

    companion object {
        const val CLOSE_NOTIFY: Byte = -1
    }
}

class TlsRecordsOrderedModel : TlsRecordsModel() {
    private val records = TlsRecords(engine, { _, _ -> 0 }, { buffer, _ -> rawWrite(buffer) }, BufferFactory.Default)

    override suspend fun send(text: String) {
        records.wrap(plain(text), Duration.INFINITE)
    }

    override suspend fun closeNotify() = records.sendCloseNotify(Duration.INFINITE)
}

/** The handler before the fix: seal, then send, nothing holding the two together. */
class UnorderedModel : TlsRecordsModel() {
    override suspend fun send(text: String) {
        val plainText = plain(text)
        while (plainText.hasRemaining()) sealAndSend(plainText)
    }

    override suspend fun closeNotify() {
        engine.closeOutbound()
        while (!engine.isOutboundDone) sealAndSend(plain(""))
    }

    private suspend fun sealAndSend(plainText: BaseJvmBuffer) {
        val out = BufferFactory.Default.allocate(SequencingEngine.PACKET).unwrapFully() as BaseJvmBuffer
        engine.wrap(plainText.byteBuffer, out.byteBuffer)
        out.resetForRead()
        rawWrite(out)
    }
}

/**
 * A lane that lets go without a second look at its queue: a turn queued between the holder's last look and its
 * letting go is stranded, and its writer never resumes. The control for [SealingLane]'s release; it MUST fail.
 */
class LaneWithoutSecondLookModel : TlsRecordsModel() {
    private val held = AtomicBoolean(false)
    private val queue = ConcurrentLinkedQueue<Pair<suspend () -> Unit, CompletableDeferred<Unit>>>()

    override suspend fun send(text: String) {
        val plainText = plain(text)
        through { while (plainText.hasRemaining()) sealOne(plainText) }
    }

    override suspend fun closeNotify() =
        through {
            engine.closeOutbound()
            val empty = plain("")
            while (!engine.isOutboundDone) sealOne(empty)
        }

    private suspend fun through(seal: suspend () -> Unit) {
        if (held.compareAndSet(false, true)) {
            seal()
            serve()
            return
        }
        val done = CompletableDeferred<Unit>()
        queue.offer(seal to done)
        if (held.compareAndSet(false, true)) serve()
        done.await()
    }

    private suspend fun serve() {
        while (true) {
            val (seal, done) = queue.poll() ?: break
            seal()
            done.complete(Unit)
        }
        held.set(false) // no second look
    }

    private suspend fun sealOne(plainText: BaseJvmBuffer) {
        val out = BufferFactory.Default.allocate(SequencingEngine.PACKET).unwrapFully() as BaseJvmBuffer
        engine.wrap(plainText.byteBuffer, out.byteBuffer)
        out.resetForRead()
        rawWrite(out)
    }
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(TlsRecordsModel::writeOne) }
                thread { actor(TlsRecordsModel::writeTwo) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(TlsRecordsModel::writeTwo) }
                thread { actor(TlsRecordsModel::close) }
            }
        }

class TlsRecordsLincheckTest {
    @Test
    fun recordsLeaveInTheOrderTheyWereSealed() {
        options().check(TlsRecordsOrderedModel::class.java)
    }

    @Test
    fun aLaneThatLetsGoWithoutASecondLookStrandsATurn() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LaneWithoutSecondLookModel::class.java) }
        assertContains(failure.message.orEmpty(), "SUSPENDED")
    }

    @Test
    fun sealingAndSendingWithNoOrderAcrossThemSendsRecordsOutOfOrder() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(UnorderedModel::class.java) }
        assertContains(failure.message.orEmpty(), "out of order")
    }
}

/**
 * Seals as an SSLEngine does, without the crypto: one record is the next sequence number and one plaintext byte, or
 * the number and [TlsRecordsModel.CLOSE_NOTIFY] once [closeOutbound] was called. Sealing is under the engine's lock,
 * as JSSE's and Conscrypt's are.
 */
class SequencingEngine : SSLEngine() {
    private var sequence = 0
    private var closing = false
    private var closed = false

    @Synchronized
    override fun wrap(
        srcs: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
        dst: ByteBuffer,
    ): SSLEngineResult {
        if (closing && !closed) {
            dst.put(sequence++.toByte()).put(TlsRecordsModel.CLOSE_NOTIFY)
            closed = true
            return SSLEngineResult(SSLEngineResult.Status.CLOSED, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING, 0, 2)
        }
        val src = srcs[offset]
        if (closed || !src.hasRemaining()) {
            return SSLEngineResult(SSLEngineResult.Status.OK, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING, 0, 0)
        }
        dst.put(sequence++.toByte()).put(src.get())
        return SSLEngineResult(SSLEngineResult.Status.OK, SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING, RECORD, 2)
    }

    @Synchronized
    override fun closeOutbound() {
        closing = true
    }

    @Synchronized
    override fun isOutboundDone(): Boolean = closed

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
        /** Plaintext bytes one record seals. */
        const val RECORD = 1

        /** The most bytes one record takes on the wire. */
        const val PACKET = 2

        private val sizesOnly: SSLSession =
            Proxy.newProxyInstance(SSLSession::class.java.classLoader, arrayOf(SSLSession::class.java)) { proxy, method, args ->
                when (method.name) {
                    "getPacketBufferSize" -> PACKET
                    "getApplicationBufferSize" -> PACKET
                    "equals" -> proxy === args[0]
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "sizes-only session"
                    else -> error("${method.name} is not used here")
                }
            } as SSLSession
    }
}
