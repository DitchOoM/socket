@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A receiver goes on where the connection's reads stopped: what they had taken from the socket and left is its first, in order, on every
 * platform, over plain TCP and over TLS.
 */
class FramesBehindAReadTests {
    private val codec = TickCodec()

    /** The frames a receiver was given, and how its connection ended. */
    private inner class Seen : TcpFrameHandler<Tick> {
        val ids = Channel<Int>(Channel.UNLIMITED)
        val end = CompletableDeferred<End>()

        override suspend fun onFrame(
            value: Tick,
            reply: TcpReply,
        ) {
            ids.trySend(value.id).getOrThrow()
        }

        override fun onEnd(end: End) {
            this.end.complete(end)
        }

        suspend fun expect(expected: IntRange) {
            for (id in expected) assertEquals(id, withTimeout(5.seconds) { ids.receive() })
        }
    }

    /** The frames [ids] in one buffer, each of [FRAME] bytes. */
    private fun frames(ids: IntRange): PlatformBuffer {
        val all = BufferFactory.Default.allocate((ids.count() * FRAME).bytes)
        for (id in ids) codec.encode(all, tick(id), EncodeContext.Empty)
        all.resetForRead()
        return all
    }

    private fun tick(id: Int) =
        Tick().also {
            it.id = id
            it.payload = FRAME - TickCodec.HEADER
        }

    private suspend fun TcpConnection.sendAll(bytes: PlatformBuffer) = write(bytes).orReturn { error("send $it") }

    /** Waits until [frames] whole frames and [more] bytes are here in one piece and reads the first frame: the rest is left behind the read. */
    private suspend fun TcpConnection.readTheFirstOf(
        frames: Int,
        more: Int = 0,
    ) = read(atLeast = frames * FRAME + more) { skip(FRAME) }.orReturn { error("read $it") }

    private fun overTcp(block: suspend (client: TcpConnection, served: TcpConnection) -> Unit) =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                block(wire.client.asTestConnection(), wire.served)
            } finally {
                wire.close()
            }
        }

    /** As [overTcp], both directions sealed; the platforms that cannot serve TLS record why they skip. */
    private fun overTls(block: suspend (client: TcpConnection, served: TcpConnection) -> Unit) =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val accepted = CompletableDeferred<TcpConnection>()
            val over = CompletableDeferred<Unit>()
            withTlsServer(FramesBehindAReadTests::class, handler = {
                accepted.complete(this)
                over.await()
            }) { port ->
                val config = TcpConfig.client(leakedConfig().withConnectTimeout(10.seconds), tls = TlsConfig.Insecure)
                try {
                    connectTcp(Dial(LOOPBACK_V4, port), config) { block(this, accepted.await()) }.orReturn { error("no connection: $it") }
                } finally {
                    over.complete(Unit)
                }
            }
        }

    private suspend fun theFramesLeftBehindAReadComeFirst(
        client: TcpConnection,
        served: TcpConnection,
    ) {
        client.sendAll(frames(1..5))
        served.readTheFirstOf(frames = 5)
        val seen = Seen()
        assertEquals(TcpReceiving.Receiving, served.receiveFrames(codec, handler = seen))
        seen.expect(2..5)
        client.sendAll(frames(6..8))
        seen.expect(6..8)
    }

    @Test
    fun theFramesLeftBehindAReadReachTheReceiverFirst() = overTcp(::theFramesLeftBehindAReadComeFirst)

    @Test
    fun theFramesLeftBehindAReadReachTheReceiverFirstUnderTls() = overTls(::theFramesLeftBehindAReadComeFirst)

    @Test
    fun theFramesLeftBehindACodecsReadReachTheReceiverFirst() =
        overTcp { client, served ->
            client.sendAll(frames(1..5))
            var first = 0
            served.read(codec) { tick: Tick -> first = tick.id }.orReturn { error("read $it") }
            assertEquals(1, first)
            val seen = Seen()
            assertEquals(TcpReceiving.Receiving, served.receiveFrames(codec, handler = seen))
            seen.expect(2..5)
        }

    private suspend fun aPartOfAFrameGoesOn(
        client: TcpConnection,
        served: TcpConnection,
    ) {
        val sent = frames(1..3)
        sent.setLimit(2 * FRAME + 5)
        client.sendAll(sent)
        served.readTheFirstOf(frames = 2, more = 5)
        val seen = Seen()
        assertEquals(TcpReceiving.Receiving, served.receiveFrames(codec, handler = seen))
        seen.expect(2..2)
        sent.setLimit(3 * FRAME)
        client.sendAll(sent)
        seen.expect(3..3)
    }

    @Test
    fun aPartOfAFrameLeftBehindAReadIsPutTogetherWithItsRest() = overTcp(::aPartOfAFrameGoesOn)

    @Test
    fun aPartOfAFrameLeftBehindAReadIsPutTogetherWithItsRestUnderTls() = overTls(::aPartOfAFrameGoesOn)

    @Test
    fun framesLeftBehindTheReadThatMetThePeersEndAreHandledBeforeItIsTold() =
        overTcp { client, served ->
            client.sendAll(frames(1..5))
            client.closeWrite().orReturn { error("our end $it") }
            served.readTheFirstOf(frames = 5)
            // More than is left: this read learns that the peer finished, and leaves what there is.
            val told = served.read(atLeast = 5 * FRAME) { error("not so many") }
            assertEquals<Any?>(End.PeerFinished, told.fold({ null }, { it }))
            val seen = Seen()
            assertEquals(TcpReceiving.Receiving, served.receiveFrames(codec, handler = seen))
            seen.expect(2..5)
            assertEquals<End>(End.PeerFinished, withTimeout(5.seconds) { seen.end.await() })
        }

    private suspend fun aBlockIsARead(
        client: TcpConnection,
        served: TcpConnection,
    ) {
        client.sendAll(frames(1..2))
        served
            .read(atLeast = 2 * FRAME) {
                assertEquals<Any>(TcpReceiving.NotReceiving.AlreadyReading, served.receiveFrames(codec, handler = Seen()))
                skip(FRAME)
            }.orReturn { error("read $it") }
        val seen = Seen()
        assertEquals(TcpReceiving.Receiving, served.receiveFrames(codec, handler = seen))
        seen.expect(2..2)
    }

    @Test
    fun aReceiverInsideAReadsBlockIsRefusedAndTheReadKeepsItsBytes() = overTcp(::aBlockIsARead)

    @Test
    fun aReceiverInsideAReadsBlockIsRefusedAndTheReadKeepsItsBytesUnderTls() = overTls(::aBlockIsARead)

    private suspend fun lostBoundary(
        client: TcpConnection,
        served: TcpConnection,
    ) {
        client.sendAll(frames(1..5))
        val tooLong = served.read(codec, maxFrameBytes = (FRAME - 1).bytes) { _: Tick -> }
        assertIs<End.Overrun>(tooLong.fold({ null }, { it }))
        val refused = served.receiveFrames(codec, handler = Seen())
        assertIs<End.Overrun>(assertIs<TcpReceiving.NotReceiving.Ended>(refused).end)
    }

    @Test
    fun aReceiverIsRefusedOnceNobodyKnowsWhereTheNextFrameBegins() = overTcp(::lostBoundary)

    @Test
    fun aReceiverIsRefusedOnceNobodyKnowsWhereTheNextFrameBeginsUnderTls() = overTls(::lostBoundary)

    private companion object {
        const val FRAME = 32
    }
}
