@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A graceful close under TLS delivers the last write. Network.framework answers a send under TLS while its last records may still be
 * inside it, and a cancel drops them, so the close waits for the answer to a send without bytes behind them before it cancels.
 * [ScriptedWire] answers in the order a test says; the relay tests do the same to the real Network.framework.
 */
class AppleTlsCloseTests {
    /** Records what the close asks of the connection, in order, and answers a send when the test says. */
    private class ScriptedWire : NwWire {
        val asked = ArrayList<String>()
        lateinit var answerNothing: (NwAnswer) -> Unit

        override fun cancel() {
            asked += "cancel"
        }

        override fun forceCancel() {
            asked += "force"
        }

        override fun sendFinal(answered: (NwAnswer) -> Unit) {
            asked += "final"
        }

        override fun sendNothing(answered: (NwAnswer) -> Unit) {
            asked += "nothing"
            answerNothing = answered
        }

        override fun receiveAndDrop(met: (NwDropped) -> Unit) {
            asked += "receive"
        }
    }

    private fun tlsGoodbye(
        clock: HandClock = HandClock(),
        told: (GoodbyeOutcome) -> Unit = {},
    ) = Goodbye(sendFinal = false, limit = 5.seconds, clock = clock, owedBound = owedBoundOf(Deadline.UntilClosed), told = told)

    @Test
    fun theConnectionIsCancelledOnlyOnceTheRecordsBehindTheLastSendAreOut() {
        val wire = ScriptedWire()
        val owed = CompletableDeferred<Unit>()
        NwConnectionRelease(wire).closeGracefully(owed, tlsGoodbye())
        assertEquals(emptyList(), wire.asked, "before the last send is answered")
        owed.complete(Unit)
        assertEquals(listOf("nothing"), wire.asked, "the last send is answered, its records may still be inside Network.framework")
        wire.answerNothing(NwAnswer.Taken)
        assertEquals(listOf("nothing", "cancel", "force"), wire.asked)
    }

    @Test
    fun sendsAnsweredLongBeforeTheCloseAreWaitedForToo() {
        val wire = ScriptedWire()
        NwConnectionRelease(wire).closeGracefully(CompletableDeferred(Unit), tlsGoodbye())
        assertEquals(listOf("nothing"), wire.asked)
        wire.answerNothing(NwAnswer.Taken)
        assertEquals(listOf("nothing", "cancel", "force"), wire.asked)
    }

    @Test
    fun aFailureOrAnAbortEndsTheWaitForTheRecords() {
        val failing = ScriptedWire()
        NwConnectionRelease(failing).apply { closeGracefully(null, tlsGoodbye()) }.failed(LINK_FAILURE)
        assertEquals(listOf("nothing", "cancel", "force"), failing.asked)

        val aborted = ScriptedWire()
        NwConnectionRelease(aborted).apply { closeGracefully(null, tlsGoodbye()) }.abort()
        assertEquals(listOf("nothing", "force"), aborted.asked)
        aborted.answerNothing(NwAnswer.Refused)
        assertEquals(listOf("nothing", "force"), aborted.asked, "a late answer ends nothing twice")
    }

    /** What was owed did not all go: neither a FIN nor the cancel that sends the close_notify may follow a part of a message. */
    @Test
    fun aCloseWhoseMessageWasCutOnlyResets() {
        for (plain in listOf(true, false)) {
            for (cutBeforeTheClose in listOf(true, false)) {
                val wire = ScriptedWire()
                val owed = CompletableDeferred<Unit>()
                val heard = ArrayList<GoodbyeOutcome>()
                val goodbye = Goodbye(plain, 5.seconds, HandClock(), owedBoundOf(Deadline.UntilClosed), heard::add)
                if (cutBeforeTheClose) owed.completeExceptionally(LINK_FAILURE)
                NwConnectionRelease(wire).closeGracefully(owed, goodbye)
                owed.completeExceptionally(LINK_FAILURE)
                assertEquals(listOf("force"), wire.asked, "plain $plain, cut before the close $cutBeforeTheClose")
                assertEquals(1, heard.size)
            }
        }
    }

    private fun plainGoodbye(heard: MutableList<GoodbyeOutcome>) =
        Goodbye(
            sendFinal = true,
            limit = 5.seconds,
            clock = HandClock(),
            owedBound = owedBoundOf(Deadline.UntilClosed),
            told = { heard += it },
        )

    /**
     * Plain TCP: Network.framework answers a send when it has passed the bytes to the socket, and that answer comes after the peer may already have read them. The
     * close is told to be over (the link's end, and its report) only when every send was answered: told at the ask, a peer that read everything and finished
     * was found with the bytes Network.framework still held, and the report said missing what had arrived.
     */
    @Test
    fun aPlainCloseIsToldOnlyOnceEverySendWasAnswered() {
        val wire = ScriptedWire()
        val owed = CompletableDeferred<Unit>()
        val heard = ArrayList<GoodbyeOutcome>()
        NwConnectionRelease(wire).closeGracefully(owed, plainGoodbye(heard))
        assertEquals(emptyList<GoodbyeOutcome>(), heard, "the sends are not answered yet: nothing is over")
        assertEquals(emptyList<String>(), wire.asked, "and no FIN goes before them")
        owed.complete(Unit)
        assertEquals(listOf("final", "receive"), wire.asked)
        assertEquals(listOf<GoodbyeOutcome>(GoodbyeOutcome.Sent), heard, "told once the last send is answered")
    }

    /** With nothing owed the close is over as soon as our direction ended. */
    @Test
    fun aPlainCloseWithNothingOwedIsToldAtOnce() {
        val wire = ScriptedWire()
        val heard = ArrayList<GoodbyeOutcome>()
        NwConnectionRelease(wire).closeGracefully(null, plainGoodbye(heard))
        assertEquals(listOf("final", "receive"), wire.asked)
        assertEquals(listOf<GoodbyeOutcome>(GoodbyeOutcome.Sent), heard)
    }

    /** A close's limits waited for in the test: [HandClock.advance] has run what became due when it returns. */
    private fun TestScope.releaseOf(wire: NwWire) =
        NwConnectionRelease(wire, CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))

    @Test
    fun aPeerThatStandsStillIsGivenUpAfterTheStallLimit() =
        runTest {
            val clock = HandClock()
            val wire = ScriptedWire()
            val told = ArrayList<GoodbyeOutcome>()
            releaseOf(wire).closeGracefully(CompletableDeferred(), tlsGoodbye(clock) { told += it })
            clock.advance(STALLED_CLOSE_LIMIT - 1.milliseconds)
            assertEquals(emptyList(), wire.asked, "given up before the limit")
            clock.advance(1.milliseconds)
            // A reset alone: a cancel would end our direction, and the peer would take what it has for all.
            assertEquals(listOf("force"), wire.asked)
            assertEquals(listOf<GoodbyeOutcome>(GoodbyeOutcome.LimitReached), told)
        }

    @Test
    fun aSlowPeerThatStillTakesBytesIsNotCut() =
        runTest {
            val clock = HandClock()
            val wire = ScriptedWire()
            val told = ArrayList<GoodbyeOutcome>()
            val owed = CompletableDeferred<Unit>()
            val release = releaseOf(wire)
            release.closeGracefully(owed, tlsGoodbye(clock) { told += it })
            // One send is answered every 40 s, five times: 200 s in all, and never the limit without an answer.
            repeat(5) {
                clock.advance(40.seconds)
                assertEquals(emptyList(), wire.asked, "cut although the peer still took bytes")
                release.progressed()
            }
            // Then it stands still: the limit counts from the last answer.
            clock.advance(STALLED_CLOSE_LIMIT - 1.milliseconds)
            assertEquals(emptyList(), wire.asked, "the last answer did not start the limit anew")
            owed.complete(Unit)
            wire.answerNothing(NwAnswer.Taken)
            assertEquals(listOf<GoodbyeOutcome>(GoodbyeOutcome.Sent), told)
        }

    /** [size] bytes of 7, written with one write. */
    private suspend fun TcpConnection.writeSevens(size: Int) =
        writeWhole(BufferFactory.Default.allocate(size.bytes).also { b -> repeat(size) { b.writeByte(7) } })

    /** [size] bytes of whatever the memory holds, written with one write: for a write that nobody reads to its end. */
    private suspend fun TcpConnection.writeAnything(size: Int) =
        writeWhole(BufferFactory.Default.allocate(size.bytes).also { it.position(size) })

    private suspend fun TcpConnection.writeWhole(whole: PlatformBuffer) {
        whole.resetForRead()
        while (whole.hasRemaining()) writeOrThrow(whole, Duration.INFINITE)
        whole.freeIfNeeded()
    }

    private suspend fun TcpConnection.countToTheEnd(): Long {
        var got = 0L
        while (true) {
            val chunk = readCopyOrNull(Deadline.Within(30.seconds)) ?: return got
            got += chunk.remaining()
            chunk.freeIfNeeded()
        }
    }

    /**
     * Forwards one connection to [upstream] and back. The direction under test runs [stand] before each [STEP] bytes it moves, so the
     * writer's close can decide while its records have nowhere to go.
     */
    private fun CoroutineScope.relay(
        listener: RawListener,
        upstream: Int,
        stepClientsBytes: Boolean,
        stand: suspend () -> Unit,
    ) = launch(Dispatchers.Default) {
        val front = listener.accept()
        val back = connectRawPeer(upstream)

        suspend fun move(
            from: RawConnection,
            to: RawConnection,
            stepped: Boolean,
        ) {
            try {
                while (true) {
                    if (stepped) stand()
                    val some = from.receive(STEP)
                    if (some.isEmpty() || !to.forward(some)) break
                }
            } finally {
                // Also when the relay is cancelled where it stands: the other side is told of the end, and does not wait for one.
                to.endOutput()
            }
        }
        try {
            val up = launch { move(front, back, stepClientsBytes) }
            move(back, front, !stepClientsBytes)
            up.join()
        } finally {
            front.close()
            back.close()
        }
    }

    private suspend fun awaitHeld(expected: Int) {
        while (NwConnectionRelease.unreleased.value != expected) delay(1.milliseconds)
    }

    private fun deliversOverASlowPath(
        clientWrites: Boolean,
        size: Int,
    ) = runTestNoTimeSkipping(timeout = 120.seconds) {
        val before = NwConnectionRelease.unreleased.value
        val writerCanGo = CompletableDeferred<Unit>()
        val received = CompletableDeferred<Long>()
        val listener = RawListener.open()
        try {
            withTlsServer(AppleTlsCloseTests::class, handler = {
                if (clientWrites) {
                    received.complete(countToTheEnd())
                } else {
                    writerCanGo.await()
                    writeSevens(size)
                }
            }) { port ->
                // Stands still after each step, until the writer's connection was cancelled (both are held till then, so one fewer is the
                // writer's), and then lets the rest through. How long it stands only chooses the order: a close that waits for its
                // records loses nothing whatever it is.
                val relaying =
                    relay(listener, port, clientWrites) {
                        withTimeoutOrNull(STILL) {
                            while (!writerCanGo.isCompleted || NwConnectionRelease.unreleased.value >= before + 2) delay(1.milliseconds)
                        }
                    }
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", listener.port), TlsConfig.Insecure, config = TransportConfig.Default.leaked())
                        .orReturn { error("no connection: $it") }
                withTimeout(30.seconds) { awaitHeld(before + 2) }
                writerCanGo.complete(Unit)
                if (clientWrites) {
                    client.writeSevens(size)
                    client.closeInBackground()
                } else {
                    received.complete(client.countToTheEnd())
                    client.closeInBackground()
                }
                assertEquals(size.toLong(), withTimeout(60.seconds) { received.await() }, "bytes that arrived of a write that answered ok")
                relaying.cancelAndJoin()
            }
        } finally {
            listener.close()
        }
    }

    @Test fun aClientsLargeWriteArrives() = deliversOverASlowPath(clientWrites = true, size = LARGE)

    @Test fun aClientsSmallWriteArrives() = deliversOverASlowPath(clientWrites = true, size = 5)

    @Test fun aClientsMiddleWriteArrives() = deliversOverASlowPath(clientWrites = true, size = 320 * 1024)

    @Test fun anAcceptedConnectionsLargeWriteArrives() = deliversOverASlowPath(clientWrites = false, size = LARGE)

    @Test fun anAcceptedConnectionsSmallWriteArrives() = deliversOverASlowPath(clientWrites = false, size = 5)

    /** The client's own hold on its connection. */
    private fun releaseOf(client: TcpConnection): NwConnectionRelease {
        lateinit var own: NwConnectionRelease
        (client.engine as NWSocketWrapper).withRelease { own = it }
        return own
    }

    /** A TLS client on an owner, as every public open gives it: its close can be waited for and answers a report. */
    private suspend fun owned(
        port: Int,
        config: TransportConfig,
    ): TcpConnection =
        ConnectionScope(CoroutineScope(SupervisorJob()), config)
            .connectTcp(Dial("127.0.0.1", port), TlsConfig.Insecure, config = config)
            .orReturn { error("no connection: $it") }

    /** A client whose peer takes nothing more, with a write far larger than every buffer between them under way, on a clock at rest. */
    private fun stuck(
        policy: Deadline,
        test: suspend CoroutineScope.(client: TcpConnection, clock: HandClock, events: ServerEvents) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 120.seconds) {
        val clock = HandClock()
        val events = ServerEvents()
        val stuck = CompletableDeferred<Unit>()
        val listener = RawListener.open()
        try {
            withTlsServer(AppleTlsCloseTests::class, handler = { countToTheEnd() }) { port ->
                val relaying = relay(listener, port, stepClientsBytes = true) { if (stuck.isCompleted) awaitCancellation() }
                val config =
                    clock
                        .config()
                        .leaked()
                        .withWritePolicy(policy)
                        .observe(Tcp.Info, events.observer)
                val client = owned(listener.port, config)
                val own = releaseOf(client)
                stuck.complete(Unit)
                val writing =
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { runCatching { client.writeAnything(HUGE) } }
                test(client, clock, events)
                // The one that was cut is not held for its peer. The client's own hold is read, not the count of every connection: that one
                // also holds the peer's and those of the tests before, which go in the background, so it can pass the number a test waits for.
                assertEquals(NwConnectionRelease.Hold.LetGo, own.hold, "the cut connection is still held after its close was told")
                writing.join()
                relaying.cancelAndJoin()
            }
        } finally {
            listener.close()
        }
    }

    @Test
    fun aCloseWhoseBoundCutsTheRecordsTellsTheObserver() =
        stuck(Deadline.Within(1.seconds)) { client, clock, events ->
            client.closeInBackground()
            clock.advance(1.seconds)
            assertEquals(GoodbyeOutcome.LimitReached, events.next<com.ditchoom.transport.Goodbye>().outcome)
        }

    @Test
    fun aCloseThatIsWaitedForSaysThatItWasCut() =
        stuck(Deadline.UntilClosed) { client, clock, _ ->
            val report = async { client.close(within = 3.seconds) }
            // The clock is at rest at 0, so this instant is the close's limit and no other wait's.
            while (withTimeout(30.seconds) { clock.sleeps.receive() } != Nanos(3.seconds.inWholeNanoseconds)) Unit
            clock.advance(3.seconds)
            assertIs<ShutdownReport.Incomplete>(withTimeout(30.seconds) { report.await() })
        }

    @Test
    fun aCloseThatIsWaitedForAnswersCleanOnceTheRecordsAreOut() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val received = CompletableDeferred<Long>()
            withTlsServer(AppleTlsCloseTests::class, handler = { received.complete(countToTheEnd()) }) { port ->
                val client = owned(port, TransportConfig.Default.leaked())
                client.writeSevens(LARGE)
                // Network.framework shows no acknowledgement counter: its records are out, and nobody sees them arrive.
                assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(client.close(within = Shutdown.DEFAULT_WITHIN)).connections)
                assertEquals(LARGE.toLong(), received.await())
            }
        }

    /** The server's clock never moves: an end that waited for the goodbye's limit would never come. */
    @Test
    fun anAcceptedConnectionsPeerSeesTheEndAtOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(AppleTlsCloseTests::class, config = HandClock().config().leaked(), handler = { writeSevens(5) }) { port ->
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", port), TlsConfig.Insecure, config = TransportConfig.Default.leaked())
                        .orReturn { error("no connection: $it") }
                assertEquals(5L, client.countToTheEnd())
                client.closeInBackground()
            }
        }

    private companion object {
        const val LARGE = 1024 * 1024
        const val HUGE = 64 * 1024 * 1024
        const val STEP = 16 * 1024
        val STILL = 20.milliseconds
    }
}
