@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.LocalStall
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.Tie
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A record of no application data (RFC 8446 section 5.1 allows it), which the JDK's engine opens but never makes: it goes past the engine. */
private val EMPTY = byteArrayOf(0x17, 0x03, 0x03, 0, 0)

private class OpensEmptyRecords(
    private val engine: SSLEngine,
) : NoRepeatEngine(engine) {
    override fun unwrap(
        src: ByteBuffer,
        dsts: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): SSLEngineResult {
        val at = src.position()
        val empty = src.remaining() >= EMPTY.size && EMPTY.indices.all { src.get(at + it) == EMPTY[it] }
        if (!empty) return super.unwrap(src, dsts, offset, length)
        src.position(at + EMPTY.size)
        return SSLEngineResult(SSLEngineResult.Status.OK, engine.handshakeStatus, EMPTY.size, 0)
    }
}

/** The record layer over a peer's engine and a wire in memory whose waits are on the test's time. */
private class TimedTls(
    test: TestScope,
    version: String,
    clock: Clock = test.handClock(),
    /** What a read of the socket takes when nothing [arrives]: waits for it, unless a test has more there at once. */
    private val more: () -> Unit = { },
) {
    private val peer: SSLEngine = testServerTlsContext().createSSLEngine().also { it.useClientMode = false }
    private val wire = Unclaimed<ByteBuffer>()
    private val scope = test
    val records: TlsRecords

    init {
        val ours = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
        ours.useClientMode = true
        ours.enabledProtocols = arrayOf(version)
        handshakeEngines(ours, peer)
        val unrepeating = OpensEmptyRecords(ours)
        records =
            TlsRecords(
                unrepeating,
                rawRead = { room, timeout ->
                    more()
                    if (!wire.isReady) {
                        withTimeoutOrNull(timeout) { wire.awaitReady() }
                            ?: throw TransportException(TransportFailure.Timeout.Read(timeout, LocalStall.Unsupported))
                    }
                    val bytes = wire.take()
                    val n = bytes.remaining()
                    unrepeating.startsAnew()
                    room.room().byteBuffer.put(bytes)
                    n
                },
                rawWrite = { from, _ -> from.byteBuffer.remaining().also { from.byteBuffer.position(from.byteBuffer.limit()) } },
                clock = clock,
                bufferFactory = BufferFactory.managed(),
                plaintexts = plaintextsOf(BufferFactory.managed()),
                ciphertextBytes = RECORD_ROOM,
                startAnswer = { send -> scope.launch { send() } },
                answerWithin = Duration.INFINITE,
            )
    }

    fun arrives(bytes: ByteArray) = wire.offer(ByteBuffer.wrap(bytes)).let { }

    fun seal(text: String): ByteArray = seal(peer, text)

    fun keyUpdate(): ByteArray = peer.beginAgain()
}

/**
 * The plaintext of a TLS connection on the JVM. The wire's bytes are symbols, because a record's ciphertext is a connection's own: the answer
 * is one record of the text "a" in [PARTS] parts, and each piece that carries nothing one record sealed as it is sent.
 */
private class TlsReadWait(
    private val version: String,
    nothing: Map<String, List<Int>>,
) : WaitSubject {
    override val name = "TCP with TLS on the JVM ($version), read"
    override val readsStop =
        ReadsStop.Cannot(
            "the wait is the deadline of one call: while this side does not read there is no call that " +
                "waits",
        )
    override val rule = WaitRule.OneEndInAll
    override val documented =
        Documented.Stated("Deadline.Within (io), applied by TlsRecords.unwrap", "Each call waits at most [duration], in all")
    override val wire = WaitWire(answer = List(PARTS) { it }, content = listOf('a'.code), nothing = nothing)
    override val tie = Tie.DeadlineFirst

    override fun TestScope.open(script: PeerScript): WaitReader {
        val tls = TimedTls(this, version)
        var record = ByteArray(0)
        script.playInto(this) { symbols ->
            var bytes = ByteArray(0)
            for (symbol in symbols) {
                bytes +=
                    when (symbol) {
                        EMPTY_RECORD -> EMPTY
                        KEY_UPDATE -> tls.keyUpdate()
                        else -> {
                            if (symbol == 0) record = tls.seal("a")
                            val part = record.size / PARTS
                            record.copyOfRange(symbol * part, if (symbol == PARTS - 1) record.size else (symbol + 1) * part)
                        }
                    }
            }
            tls.arrives(bytes)
        }
        return WaitReader { deadline ->
            try {
                val read = tls.records.unwrap(deadline)
                WaitAnswer.Answered(List(read.remaining()) { read.readByte().toInt() }).also { tls.records.giveBack(read) }
            } catch (e: TransportException) {
                when (val why = e.failure) {
                    is TransportFailure.Timeout.Read -> {
                        assertEquals(deadline, why.deadline, "the wait the caller asked for")
                        WaitAnswer.Passed
                    }
                    else -> WaitAnswer.Ended("$why")
                }
            }
        }
    }

    companion object {
        const val PARTS = 6
        const val EMPTY_RECORD = 100
        const val KEY_UPDATE = 101
    }
}

class Tls13ReadWaitTests :
    WaitSuite(
        TlsReadWait(
            "TLSv1.3",
            mapOf("empty record" to listOf(TlsReadWait.EMPTY_RECORD), "KeyUpdate" to listOf(TlsReadWait.KEY_UPDATE)),
        ),
    )

class Tls12ReadWaitTests : WaitSuite(TlsReadWait("TLSv1.2", mapOf("empty record" to listOf(TlsReadWait.EMPTY_RECORD))))

class TlsReadWaitTests {
    /**
     * With the deadline far away, or none, the count of them ends the read. The JDK's own engine opens an empty record and makes none, so the
     * record goes past it ([OpensEmptyRecords]).
     */
    @Test
    fun recordsOfNothingWithoutAPauseEndAReadWhateverItsDeadline() =
        runTest {
            for (deadline in listOf(3600.seconds, Duration.INFINITE)) {
                var reads = 0
                lateinit var tls: TimedTls
                tls =
                    TimedTls(this, "TLSv1.3") {
                        check(++reads < 10_000) { "read on for ever" }
                        tls.arrives(EMPTY)
                    }
                val ended = assertFailsWith<TransportException> { tls.records.unwrap(deadline) }
                assertIs<TransportFailure.Tls>(ended.failure)
                assertEquals(34, reads, "32 in a row are taken, and the 33rd is judged when more is asked for")
            }
        }

    /** Records of nothing with no pause between them never make the read wait: it ends once its wait is over all the same. */
    @Test
    fun recordsOfNothingWithoutAPauseDoNotHoldAReadWhoseWaitIsOver() =
        runTest {
            var reads = 0
            var flood = true
            val clock =
                object : Clock {
                    override fun now(): Nanos = Nanos(reads * 1_000_000_000L)

                    override suspend fun sleepUntil(time: Nanos) = error("the socket has bytes at every look")
                }
            lateinit var tls: TimedTls
            tls =
                TimedTls(this, "TLSv1.3", clock) {
                    check(++reads < 10_000) { "read on for ever" }
                    if (flood) tls.arrives(EMPTY)
                }
            val passed = assertFailsWith<TransportException> { tls.records.unwrap(5.seconds) }
            assertEquals(5.seconds, assertIs<TransportFailure.Timeout.Read>(passed.failure).deadline)
            flood = false
            tls.arrives(tls.seal("after"))
            assertEquals("after".length, tls.records.unwrap(5.seconds).remaining(), "the connection goes on")
        }
}
