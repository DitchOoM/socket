package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.StreamOnThrow
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a throw out of a stream's block or handler cuts, on virtual time and in forced order (no waiting on a clock, no repeats):
 * [OnThrow.Cut] resets that stream only, [OnThrow.Finish] ends it as if the block had returned, [StreamOnThrow.CutConnection]
 * cuts the connection, and [StreamOnThrow.Inherit] is whatever the connection's owner says. A stream's reset never ends the
 * connection or another stream (owner rule: a throw ends the smallest unit).
 */
@OptIn(InternalQuicApi::class)
class StreamOnThrowVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** A scenario of one pair, bounded so a stuck wait fails the test instead of the run. */
    private fun scenario(body: suspend CoroutineScope.(VirtualPair) -> Unit) =
        VirtualPair.with(options) { pair -> withTimeout(20.seconds) { body(pair) } }

    /** Cancels the server's handling and runs the pair until it has ended: a cancelled handler's reset waits on the pair's clock. */
    private suspend fun VirtualPair.endHandling(handling: Job) {
        handling.cancel()
        runUntil { handling.isCompleted }
    }

    private class Boom : RuntimeException("the block threw")

    /** What a peer's receive half has seen of one stream so far. */
    private class Seen {
        var bytes = 0
        var end: ScopedRead.NoData? = null
    }

    private fun CoroutineScope.watch(receive: QuicReceiveStream): Seen {
        val seen = Seen()
        launch {
            while (seen.end == null) {
                receive.seam.read { it.remaining() }.fold({ seen.bytes += it }, { seen.end = it })
            }
        }
        return seen
    }

    private fun receiveOf(incoming: QuicIncomingStream): QuicReceiveStream =
        when (incoming) {
            is QuicStream -> incoming.receive
            is QuicReceiveStream -> incoming
        }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    /** A server whose handler hands every incoming stream to [arrived] and holds it open. */
    private fun CoroutineScope.holdingServer(
        server: QuicConnection,
        arrived: Channel<QuicIncomingStream>,
    ) = launch {
        server.acceptEachStream {
            arrived.trySend(this)
            awaitCancellation()
        }
    }

    private suspend fun VirtualPair.arrivedStream(
        arrived: Channel<QuicIncomingStream>,
        scope: CoroutineScope,
    ): Seen {
        var next: QuicIncomingStream? = null
        scope.launch { next = arrived.receive() }
        runUntil { next != null }
        return scope.watch(receiveOf(checkNotNull(next)))
    }

    /** Opens a block with [onThrow] that writes [PAYLOAD] bytes, then throws; answers what reached the caller. */
    private suspend fun VirtualPair.throwingBlock(
        client: QuicConnection,
        onThrow: StreamOnThrow,
        scope: CoroutineScope,
    ): Throwable? {
        var done = false
        var thrown: Throwable? = null
        scope.launch {
            try {
                client.openStream(onThrow = onThrow) {
                    assertIs<StreamWrite.Written>(send.seam.writeAndFree(payload()))
                    throw Boom()
                }
            } catch (e: Boom) {
                thrown = e
            }
            done = true
        }
        runUntil { done }
        return thrown
    }

    /** A second stream still works: [PAYLOAD] bytes and a finish reach the server. */
    private suspend fun VirtualPair.assertAnotherStreamCarriesOn(
        client: QuicConnection,
        arrived: Channel<QuicIncomingStream>,
        scope: CoroutineScope,
    ) {
        scope.launch {
            client
                .openStream {
                    assertIs<StreamWrite.Written>(send.seam.writeAndFree(payload()))
                }.getOrElse { throw AssertionError("no second stream: $it") }
        }
        val seen = arrivedStream(arrived, scope)
        runUntil { seen.end != null }
        assertSame(ScopedRead.End.PeerFinished, seen.end)
        assertEquals(PAYLOAD, seen.bytes)
    }

    @Test
    fun aCutThrowResetsThatStreamOnlyAndTheConnectionAndOtherStreamsCarryOn() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = Channel<QuicIncomingStream>(Channel.UNLIMITED)
            val handling = holdingServer(server, arrived)

            val thrown = pair.throwingBlock(client, OnThrow.Cut, this)
            assertIs<Boom>(thrown, "the throw goes on to the caller")
            val cut = pair.arrivedStream(arrived, this)
            pair.runUntil { cut.end != null }
            assertIs<ScopedRead.End.PeerReset>(cut.end)

            assertIs<QuicConnectionLife.Open>(client.life(), "one stream's reset did not end the connection")
            assertIs<QuicConnectionLife.Open>(server.life())
            pair.assertAnotherStreamCarriesOn(client, arrived, this)
            pair.endHandling(handling)
        }

    @Test
    fun aFinishThrowEndsThatStreamAsIfTheBlockReturnedAndTheThrowStillReachesTheCaller() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = Channel<QuicIncomingStream>(Channel.UNLIMITED)
            val handling = holdingServer(server, arrived)

            val thrown = pair.throwingBlock(client, OnThrow.Finish, this)
            assertIs<Boom>(thrown, "a block that answers a value cannot invent one: the throw goes on after the stream is finished")
            val finished = pair.arrivedStream(arrived, this)
            pair.runUntil { finished.end != null }
            assertSame(ScopedRead.End.PeerFinished, finished.end)
            assertEquals(PAYLOAD, finished.bytes, "what was written before the throw arrived whole")
            assertIs<QuicConnectionLife.Open>(client.life())
            pair.endHandling(handling)
        }

    @Test
    fun aCutConnectionThrowEndsTheWholeConnectionOnBothSides() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = Channel<QuicIncomingStream>(Channel.UNLIMITED)
            val handling = holdingServer(server, arrived)
            var clientEnded = false
            var serverEnded = false
            launch {
                client.awaitEnd()
                clientEnded = true
            }
            launch {
                server.awaitEnd()
                serverEnded = true
            }

            val thrown = pair.throwingBlock(client, StreamOnThrow.CutConnection, this)
            assertIs<Boom>(thrown)
            pair.runUntil { clientEnded && serverEnded }
            assertIs<QuicConnectionLife.Ended>(client.life())
            pair.endHandling(handling)
        }

    @Test
    fun anInheritThrowDoesWhatTheConnectionsOwnerSaysAndCutsByDefault() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = Channel<QuicIncomingStream>(Channel.UNLIMITED)
            val handling = holdingServer(server, arrived)

            // No owner has said anything: the default is a cut.
            assertIs<Boom>(pair.throwingBlock(client, StreamOnThrow.Inherit, this))
            val cut = pair.arrivedStream(arrived, this)
            pair.runUntil { cut.end != null }
            assertIs<ScopedRead.End.PeerReset>(cut.end)

            // An owner whose throw rule is Finish makes the same call finish its stream.
            client.ownedWith(OnThrow.Finish)
            assertIs<Boom>(
                pair.throwingBlock(client, StreamOnThrow.Inherit, this),
                "the owner's Finish ends the stream, and the block's throw goes on",
            )
            val finished = pair.arrivedStream(arrived, this)
            pair.runUntil { finished.end != null }
            assertSame(ScopedRead.End.PeerFinished, finished.end)

            // And a block that names its own rule keeps it whatever the owner says.
            assertIs<Boom>(pair.throwingBlock(client, OnThrow.Cut, this))
            val named = pair.arrivedStream(arrived, this)
            pair.runUntil { named.end != null }
            assertIs<ScopedRead.End.PeerReset>(named.end)
            assertIs<QuicConnectionLife.Open>(client.life())
            pair.endHandling(handling)
        }

    @Test
    fun aHandlerThatThrowsResetsItsOwnStreamOnlyAndTheConnectionAndOtherStreamsCarryOn() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = Channel<QuicIncomingStream>(Channel.UNLIMITED)
            var first = true
            val handling =
                launch {
                    server.acceptEachStream(OnThrow.Cut) {
                        if (first) {
                            first = false
                            throw Boom()
                        }
                        arrived.trySend(this)
                        awaitCancellation()
                    }
                }
            var thrownAt: QuicStream? = null
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                thrownAt = stream
            }
            pair.runUntil { thrownAt != null }
            val seen = watch(checkNotNull(thrownAt).receive)
            pair.runUntil { seen.end != null }
            assertIs<ScopedRead.End.PeerReset>(seen.end, "the stream whose handler threw was reset")

            assertIs<QuicConnectionLife.Open>(client.life())
            assertIs<QuicConnectionLife.Open>(server.life())
            pair.assertAnotherStreamCarriesOn(client, arrived, this)
            pair.endHandling(handling)
        }

    /** The end the peer reads when what the server sent arrives last sent first: a reset sent after the finish would come before it. */
    private fun afterItsFinish(ends: () -> Nothing) =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            var finished = false
            val handling =
                launch {
                    server.acceptEachStream(OnThrow.Cut) {
                        val stream = assertIs<QuicStream>(this)
                        assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload(), SendEnd.Finish))
                        finished = true
                        ends()
                    }
                }
            var asked: QuicStream? = null
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                asked = stream
            }
            pair.runUntil { asked != null }
            pair.hold(End.Server)
            val seen = watch(checkNotNull(asked).receive)
            pair.runUntil { finished }
            pair.runFor(50.milliseconds)
            pair.releaseReversed(End.Server)
            pair.runFor(5.seconds)
            pair.endHandling(handling)
            assertSame(ScopedRead.End.PeerFinished, seen.end)
            assertEquals(PAYLOAD, seen.bytes)
        }

    @Test
    fun aHandlerThatThrewAfterItsFinishKeepsIt() = afterItsFinish { throw Boom() }

    @Test
    fun aHandlerWhoseOwnTimeLimitPassedAfterItsFinishKeepsIt() = afterItsFinish { throw CancellationException("the handler's own") }

    @Test
    fun aHandlerThatFailsAfterItWasCancelledResetsItsStreamToo() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val handling =
                launch {
                    server.acceptEachStream(OnThrow.Cut) {
                        currentCoroutineContext().cancel()
                        throw Boom()
                    }
                }
            var asked: QuicStream? = null
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                asked = stream
            }
            pair.runUntil { asked != null }
            val seen = watch(checkNotNull(asked).receive)
            pair.runFor(1.seconds)
            val end = seen.end
            // Before anything can fail: a handler that is cancelled waits on the pair's clock, which only a running test moves.
            pair.endHandling(handling)
            assertIs<ScopedRead.End.PeerReset>(end)
        }

    @Test
    fun aCancelledHandlerOfAReceiveOnlyStreamStopsIt() =
        scenario { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = Channel<QuicIncomingStream>(Channel.UNLIMITED)
            val handling = holdingServer(server, arrived)
            launch {
                val stream = client.openUni().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.seam.writeAndFree(payload()))
            }
            var held: CoreReceiveStream? = null
            launch { held = assertIs<CoreReceiveStream>(arrived.receive()) }
            pair.runUntil { held != null }
            assertEquals(PlainState.Open, checkNotNull(held).readState())
            pair.endHandling(handling)
            assertEquals(PlainState.Done, checkNotNull(held).readState(), "its peer goes on sending to nobody")
        }

    private companion object {
        const val PAYLOAD = 600
    }
}
