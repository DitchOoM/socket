@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.Provider
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A trust check that blocks (a revocation lookup, a slow store) does not hold the caller past its budget: the budget's end is a
 * cancel of the handshake, and the caller has it at once, on either engine (the JDK checks in a delegated task, Conscrypt inside
 * its unwrap). And a chain already refused when the budget rings is a refusal, not a timeout.
 */
class TlsHandshakeAbandonedTests {
    private val engines: List<Pair<String, Provider?>> = listOf("JDK" to null, "Conscrypt" to Conscrypt.newProvider())

    /** A trust manager whose verdict on the server is [verdict]'s. */
    private class Judge(
        private val verdict: () -> Unit,
    ) : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = verdict()

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    /** A client handshake against a JDK server engine in memory, its chain judged by [verdict]. */
    private fun client(
        provider: Provider?,
        factory: BufferFactory = BufferFactory.managed(),
        plaintexts: ReadBufferSource = plaintextsOf(factory),
        lanes: HandshakeLanes = HandshakeLanes.Process,
        verdict: () -> Unit,
    ): JvmTlsHandler {
        val context = if (provider != null) SSLContext.getInstance("TLS", provider) else SSLContext.getInstance("TLS")
        context.init(null, arrayOf(Judge(verdict)), null)
        val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
        val toClient = Channel<ByteArray>(Channel.UNLIMITED)
        val heard = ByteBuffer.allocate(1 shl 17)
        return JvmTlsHandler(
            config = TlsConfig.Default.withCertificateCheck(CertificateCheck.Skipped),
            side = TlsSide.Client(Host("names.test"), Port(443)),
            rawRead = { room, _ ->
                val bytes = toClient.receive()
                room.room().byteBuffer.put(bytes)
                bytes.size
            },
            rawWrite = { from, _ ->
                val n = from.byteBuffer.remaining()
                heard.put(from.byteBuffer)
                server.answer(heard).forEach { toClient.trySend(it) }
                n
            },
            bufferFactory = factory,
            plaintexts = plaintexts,
            engineFor = { context.createSSLEngine("names.test", 443).apply { useClientMode = true } },
            clock = Clocks.System.monotonic,
            lanes = lanes,
            answerWithin = Duration.INFINITE,
        )
    }

    /** The accepting end of a handshake with a JSSE client in memory, on [lanes]. */
    private fun acceptor(lanes: HandshakeLanes): JvmTlsHandler {
        val peer = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("names.test", 443)
        peer.useClientMode = true
        peer.beginHandshake()
        val toServer = Channel<ByteArray>(Channel.UNLIMITED)
        val heard = ByteBuffer.allocate(1 shl 17)
        peer.answer(ByteBuffer.allocate(0).also { it.flip() }).forEach { toServer.trySend(it) }
        val factory = BufferFactory.managed()
        return JvmTlsHandler(
            config = TlsConfig.Default,
            side = TlsSide.Server(TlsServerContexts.of(TlsServerConfig.of(testServerIdentity()))),
            rawRead = { room, _ ->
                val bytes = toServer.receive()
                room.room().byteBuffer.put(bytes)
                bytes.size
            },
            rawWrite = { from, _ ->
                val n = from.byteBuffer.remaining()
                heard.put(from.byteBuffer)
                peer.answer(heard).forEach { toServer.trySend(it) }
                n
            },
            bufferFactory = factory,
            plaintexts = plaintextsOf(factory),
            clock = Clocks.System.monotonic,
            lanes = lanes,
            answerWithin = Duration.INFINITE,
        )
    }

    /** Waits for a check to hold, as a trust manager that does not give up when it is interrupted does. */
    private fun CountDownLatch.awaitUninterruptibly() {
        while (true) {
            try {
                await()
                return
            } catch (_: InterruptedException) {
                // kept waiting: this is the check that nothing can end
            }
        }
    }

    /** What this server engine sends for what it [heard], a record each. */
    private fun SSLEngine.answer(heard: ByteBuffer): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val sink = ByteBuffer.allocate(1 shl 15)
        while (true) {
            when (handshakeStatus) {
                HandshakeStatus.NEED_TASK -> while (true) (delegatedTask ?: break).run()
                HandshakeStatus.NEED_WRAP -> seal(this, "").let { if (it.isNotEmpty()) out += it }
                else -> {
                    heard.flip()
                    val moved = unwrap(heard, sink).bytesConsumed()
                    heard.compact()
                    if (moved == 0) return out
                }
            }
        }
    }

    @Test
    fun aTrustCheckThatBlocksDoesNotHoldTheCallerPastItsBudget() {
        for ((name, provider) in engines) {
            val checking = CompletableDeferred<Unit>()
            val verdict = CountDownLatch(1)
            val handler =
                client(provider) {
                    checking.complete(Unit)
                    verdict.await()
                }
            runBlocking {
                try {
                    val dial = async(Dispatchers.Default) { handler.handshake(Duration.INFINITE) }
                    withTimeout(HANG_GUARD) { checking.await() }
                    // What the dial's budget does when it rings.
                    dial.cancel()
                    withTimeout(HANG_GUARD) { dial.join() }
                    assertTrue(dial.isCancelled, name)
                } finally {
                    verdict.countDown()
                }
            }
        }
    }

    /** The verdict that comes after the caller left is dropped, whatever it is, and what the handshake held goes back to the factory. */
    @Test
    fun theHandshakeLeftBehindGivesBackWhatItHeldWhateverTheVerdict() {
        for ((name, provider) in engines) {
            for (refuses in listOf(false, true)) {
                val factory = CountingFactory()
                val pool = plaintextsOf(factory)
                val checking = CompletableDeferred<Unit>()
                val verdict = CountDownLatch(1)
                val handler =
                    client(provider, factory, pool) {
                        checking.complete(Unit)
                        verdict.await()
                        if (refuses) throw CertificateException("no")
                    }
                runBlocking {
                    try {
                        val dial = async(Dispatchers.Default) { handler.handshake(Duration.INFINITE) }
                        withTimeout(HANG_GUARD) { checking.await() }
                        dial.cancelAndJoin()
                        // What the connection does then: the handler lets go, and its pool closes, while the check still blocks.
                        handler.release()
                        pool.close()
                    } finally {
                        verdict.countDown()
                    }
                    withTimeout(HANG_GUARD) { while (factory.outstanding != 0) yield() }
                }
                assertEquals(0, factory.doubleFrees, "$name, refuses $refuses")
            }
        }
    }

    /** The budget rings while the refusal is being told apart (its message is read first there): the refusal stands. */
    @Test
    fun aChainRefusedAsTheBudgetRingsIsARefusal() {
        for ((name, provider) in engines) {
            lateinit var dial: Job
            val refusal =
                object : CertificateException(CertPathValidatorException("Trust anchor for certification path not found.")) {
                    override val message: String get() {
                        // Only where the handshake that ended is told: the JDK's engine reads it too, while the check still runs.
                        if (Throwable().stackTrace.any { it.methodName == "told" }) dial.cancel()
                        return "Trust anchor for certification path not found."
                    }
                }
            val handler = client(provider) { throw refusal }
            var ended: Throwable = AssertionError("the handshake did not fail")
            runBlocking {
                dial =
                    async(Dispatchers.Default, start = CoroutineStart.LAZY) {
                        try {
                            handler.handshake(Duration.INFINITE)
                        } catch (e: Throwable) {
                            ended = e
                        }
                    }
                dial.start()
                withTimeout(HANG_GUARD) { dial.join() }
            }
            assertTrue(dial.isCancelled, "$name: the budget rang while the refusal was read")
            val failure = assertIs<TransportException>(ended, name).failure
            assertIs<TransportFailure.Tls.ServerCertificateRejected>(failure, "$name: ${failure.description}")
        }
    }

    /**
     * 64 trust checks that cannot be ended hold 64 threads after their callers left, and the next dial and an accept still shake
     * hands at once: a seat belongs to its caller, so what a caller leaves behind takes none.
     */
    @Test
    fun sixtyFourChecksWhoseCallersLeftStopNeitherTheNextDialNorAnAccept() {
        for ((name, provider) in engines) {
            val hold = CountDownLatch(1)
            val entered = Channel<Unit>(Channel.UNLIMITED)
            val lanes = HandshakeLanes.Process
            runBlocking {
                try {
                    val callers =
                        (1..HANDSHAKE_CALLERS).map {
                            val handler =
                                client(provider) {
                                    entered.trySend(Unit)
                                    hold.awaitUninterruptibly()
                                }
                            async(Dispatchers.Default) { handler.handshake(Duration.INFINITE) }
                        }
                    repeat(HANDSHAKE_CALLERS) { withTimeout(HANG_GUARD) { entered.receive() } }
                    callers.forEach { it.cancelAndJoin() }
                    assertEquals(HANDSHAKE_CALLERS, lanes.dials.leftBehind, name)
                    withTimeout(HANG_GUARD) { client(provider) {}.handshake(Duration.INFINITE) }
                    withTimeout(HANG_GUARD) { acceptor(lanes).handshake(Duration.INFINITE) }
                } finally {
                    hold.countDown()
                }
                withTimeout(HANG_GUARD) { while (lanes.dials.leftBehind != 0) yield() }
            }
        }
    }

    /** Every seat of both lanes had a handshake whose peer says nothing: they wait in none, and the next dial and accept shake hands. */
    @Test
    fun handshakesThatWaitForTheirPeerKeepNoSeat() {
        val lanes = HandshakeLanes(dials = HandshakeLane(callers = 2), accepts = HandshakeLane(callers = 2))
        val waiting = Channel<Unit>(Channel.UNLIMITED)
        val factory = BufferFactory.managed()

        fun quiet(side: TlsSide) =
            JvmTlsHandler(
                config = TlsConfig.Insecure,
                side = side,
                rawRead = { _, _ ->
                    waiting.trySend(Unit)
                    awaitCancellation()
                },
                rawWrite = { from, _ -> from.byteBuffer.remaining().also { from.byteBuffer.position(from.byteBuffer.limit()) } },
                bufferFactory = factory,
                plaintexts = plaintextsOf(factory),
                clock = HandClock(),
                lanes = lanes,
                answerWithin = Duration.INFINITE,
            )
        val server = TlsSide.Server(TlsServerContexts.of(TlsServerConfig.of(testServerIdentity())))
        val client = TlsSide.Client(Host("names.test"), Port(443))
        runBlocking {
            val callers =
                listOf(server, server, client, client).map { side ->
                    async(Dispatchers.Default) { quiet(side).handshake(Duration.INFINITE) }
                }
            repeat(callers.size) { withTimeout(HANG_GUARD) { waiting.receive() } }
            withTimeout(HANG_GUARD) { client(null, lanes = lanes) {}.handshake(Duration.INFINITE) }
            withTimeout(HANG_GUARD) { acceptor(lanes).handshake(Duration.INFINITE) }
            callers.forEach { it.cancelAndJoin() }
        }
        assertEquals(0, lanes.dials.leftBehind + lanes.accepts.leftBehind)
    }

    /** A caller that leaves interrupts its check: one that can be interrupted ends, and its thread is not left behind. */
    @Test
    fun aCallerThatLeavesInterruptsItsCheck() {
        for ((name, provider) in engines) {
            val hold = CountDownLatch(1)
            val checking = CompletableDeferred<Unit>()
            val lanes = HandshakeLanes()
            val handler =
                client(provider, lanes = lanes) {
                    checking.complete(Unit)
                    hold.await()
                }
            runBlocking {
                try {
                    val dial = async(Dispatchers.Default) { handler.handshake(Duration.INFINITE) }
                    withTimeout(HANG_GUARD) { checking.await() }
                    dial.cancelAndJoin()
                    withTimeout(HANG_GUARD) { while (lanes.dials.leftBehind != 0) yield() }
                } finally {
                    hold.countDown()
                }
            }
            assertEquals(0, lanes.dials.leftBehind, name)
        }
    }

    /**
     * Left-behind threads are counted apart from seats: below the cap they cost a dial nothing, at the cap the next dial is refused
     * at once with a typed fault (it never waits for them), and it is admitted again as soon as one thread returns.
     */
    @Test
    fun aLaneAtItsCapOfLeftBehindThreadsRefusesAtOnceAndAdmitsAgainWhenOneReturns() {
        for ((name, provider) in engines) {
            val holds = listOf(CountDownLatch(1), CountDownLatch(1))
            val entered = Channel<Unit>(Channel.UNLIMITED)
            val lanes =
                HandshakeLanes(
                    dials = HandshakeLane(callers = 2, leftBehindCap = 2),
                    accepts = HandshakeLane(callers = 2, leftBehindCap = 2),
                )
            runBlocking {
                try {
                    for ((i, hold) in holds.withIndex()) {
                        val handler =
                            client(provider, lanes = lanes) {
                                entered.trySend(Unit)
                                hold.awaitUninterruptibly()
                            }
                        val dial = async(Dispatchers.Default) { handler.handshake(Duration.INFINITE) }
                        withTimeout(HANG_GUARD) { entered.receive() }
                        dial.cancelAndJoin()
                        assertEquals(i + 1, lanes.dials.leftBehind, name)
                        if (i == 0) withTimeout(HANG_GUARD) { client(provider, lanes = lanes) {}.handshake(Duration.INFINITE) }
                    }
                    val refused =
                        assertFailsWith<TransportException>(name) {
                            withTimeout(HANG_GUARD) { client(provider, lanes = lanes) {}.handshake(Duration.INFINITE) }
                        }
                    assertEquals(TlsFault.SetupFailed(TlsSetupStep.HandshakeThread), refused.failure, name)
                    // The accepts' lane is its own.
                    withTimeout(HANG_GUARD) { acceptor(lanes).handshake(Duration.INFINITE) }
                    holds[0].countDown()
                    withTimeout(HANG_GUARD) { while (lanes.dials.leftBehind != 1) yield() }
                    withTimeout(HANG_GUARD) { client(provider, lanes = lanes) {}.handshake(Duration.INFINITE) }
                } finally {
                    holds.forEach { it.countDown() }
                }
            }
        }
    }

    /** Waiting for a seat is the caller's wait: its budget ends it (virtual time), the handshake never starts, the holder is untouched. */
    @Test
    fun waitingForASeatCountsAgainstTheCallersBudget() =
        runTest {
            val hold = CountDownLatch(1)
            val entered = Channel<Unit>(Channel.UNLIMITED)
            val lanes = HandshakeLanes(dials = HandshakeLane(callers = 1, leftBehindCap = 1))
            val holder =
                client(null, lanes = lanes) {
                    entered.trySend(Unit)
                    hold.awaitUninterruptibly()
                }
            val waiting = client(null, lanes = lanes) { entered.trySend(Unit) }
            try {
                val first = async(Dispatchers.Default) { holder.handshake(Duration.INFINITE) }
                withContext(Dispatchers.Default) { withTimeout(HANG_GUARD) { entered.receive() } }
                assertFailsWith<TimeoutCancellationException> { withTimeout(30.seconds) { waiting.handshake(Duration.INFINITE) } }
                assertTrue(entered.tryReceive().isFailure, "the dial that waited never began a handshake")
                assertTrue(first.isActive)
                // Accepts have seats of their own.
                withContext(Dispatchers.Default) { withTimeout(HANG_GUARD) { acceptor(lanes).handshake(Duration.INFINITE) } }
                first.cancel()
            } finally {
                hold.countDown()
            }
        }

    private companion object {
        val HANG_GUARD = 10.seconds
    }
}
