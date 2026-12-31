package com.ditchoom.websocket

import com.ditchoom.outcome.End
import com.ditchoom.sansio.testkit.LiveBuffers
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a peer can make this client hold, and what a connection's end leaves behind, in milliseconds on a virtual link:
 * no sockets, no sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsBoundsAndEndsTest {
    private val request = WsRequest("example.com", "/echo")

    /** A peer that sends faster than the application reads is held at the link: the client keeps one piece, the rest stays unread. */
    @Test
    fun aFloodWhileTheReaderHoldsAMessageStaysAtTheLinkAndNothingIsQueued() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val release = CompletableDeferred<Unit>()
            val all = mutableListOf<String>()
            val run =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        while (all.size < FLOOD + 1) {
                            val one =
                                ws.read {
                                    // the first message is held while the peer floods
                                    if (all.isEmpty()) release.await()
                                    it.text()
                                }
                            all += one.fold({ it }, { error("ended: $it") })
                        }
                    }
                }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 16)
            h.feed(serverFrame(1, "m0".encodeToByteArray()).buffer())
            val frame = serverFrame(1, ByteArray(100) { 'a'.code.toByte() })
            repeat(FLOOD) { h.feed(frame.copyOf().buffer()) }
            // Held below the machine: at most one more message was taken, the rest is still unread at the link.
            assertTrue(
                h.held >= (FLOOD - 2L) * frame.size,
                "the client took the flood into its own memory; the link holds only ${h.held} B",
            )
            assertTrue(all.isEmpty())
            release.complete(Unit)
            h.room(1 shl 16)
            assertEquals(FLOOD + 1, all.size, "every message arrives once the reader lets go: ${all.size}")
            assertEquals("m0", all.first())
            peerCloses(h)
            run.await()
        }

    /** Pings are answered, not queued: a flood of them leaves at most the carrier's few pong slots to write, the newest among them. */
    @Test
    fun aPingFloodWithNoRoomToAnswerHoldsAtMostAFewPongsAndTheNewest() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val run = async { WebSocket.connect(transport, request) { ws -> ws.read { it.text() } } }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 16)
            h.discardOutput()
            h.room(0)
            repeat(PINGS) { i -> h.feed(serverFrame(9, byteArrayOf((i shr 8).toByte(), i.toByte())).buffer()) }
            h.room(1 shl 16)
            val pongs = parseClientFrames(h.writtenBytes().toBytes()).filter { it.opcode == 10 }
            assertTrue(pongs.size in 1..16, "${pongs.size} pongs held for $PINGS pings")
            val last = pongs.last().payload
            assertEquals(PINGS - 1, ((last[0].toInt() and 0xFF) shl 8) or (last[1].toInt() and 0xFF))
            h.feed(serverFrame(1, "x".encodeToByteArray()).buffer())
            peerCloses(h)
            run.await()
        }

    /** Pings behind a message the reader still holds are answered from the same few slots: nothing of them queues up. */
    @Test
    fun aPingFloodBehindAHeldMessageStillHoldsAtMostAFewPongs() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val release = CompletableDeferred<Unit>()
            val run = async { WebSocket.connect(transport, request) { ws -> ws.read { release.await() } } }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 16)
            h.discardOutput()
            h.feed(serverFrame(1, "held".encodeToByteArray()).buffer())
            h.room(0)
            repeat(PINGS) { i -> h.feed(serverFrame(9, byteArrayOf((i shr 8).toByte(), i.toByte())).buffer()) }
            h.room(1 shl 16)
            val pongs = parseClientFrames(h.writtenBytes().toBytes()).filter { it.opcode == 10 }
            assertTrue(pongs.size <= 16, "${pongs.size} pongs held for $PINGS pings behind a held message")
            release.complete(Unit)
            peerCloses(h)
            run.await()
        }

    /** A send that the connection's end overtakes reports the end; it is never Ok. */
    @Test
    fun aSendAfterTheLinkWasLostReportsTheEnd() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val run =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        ws.read { it.text() }
                        ws.send("too late")
                    }
                }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 16)
            h.lose()
            val sent = run.await()
            assertTrue(sent.fold({ false }, { true }), "a send on a lost link answered $sent")
        }

    /** Cancelling a parked send gives its buffer back and leaves the connection open for the next send. */
    @Test
    fun aCancelledSendLeavesTheConnectionUsableAndLeaksNothing() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val memory = LiveBuffers()
            val transport = VirtualTransport(VirtualClock(), memory)
            val run =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        val parked = async { ws.send("never taken") }
                        parked.cancel()
                        val second = ws.send("after the cancel")
                        second
                    }
                }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(0)
            h.room(1 shl 16)
            val frames = parseClientFrames(h.writtenBytes().toBytes())
            assertTrue(frames.any { it.payload.decodeToString() == "after the cancel" }, "frames: $frames")
            h.feed(serverFrame(8, closePayload(1000)).buffer())
            h.finish()
            run.await()
            memory.assertNoneLive()
        }

    /** The job the connection runs on is done when its end came: a peer that closes leaves no active child behind it. */
    @Test
    fun whenThePeerClosesNoJobOfTheConnectionIsLeftActive() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val left =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        val end = ws.read { it.text() }
                        assertTrue(end.fold({ false }, { true }))
                        // The runner is still unwinding as the reader resumes; it must finish on its own, with no close() from us.
                        kotlinx.coroutines.withTimeoutOrNull(1.seconds) {
                            coroutineContext.job.children
                                .toList()
                                .joinAll()
                        }
                    }
                }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 16)
            h.feed(serverFrame(8, closePayload(1000)).buffer())
            h.finish()
            assertEquals(Unit, left.await(), "a job of the connection stayed active after the peer closed")
        }

    /** The connection ends for the application when the peer ends it, with no close() of ours: connect returns once the block does. */
    @Test
    fun connectReturnsAfterThePeerEndedWithNoCloseFromUs() =
        runTest(UnconfinedTestDispatcher(), timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val run =
                async {
                    WebSocket.connect(transport, request) { ws ->
                        ws.receiveEach(com.ditchoom.io.message.MessageLimit.Default) { }
                    }
                }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 16)
            h.feed(serverFrame(8, closePayload(1001)).buffer())
            h.finish()
            val end = run.await()
            assertIs<End.PeerClosed>(end, "$end")
        }

    /** The peer answers our close (or opens its own) and the link ends: what lets a block that returned finish its in-order close. */
    private fun peerCloses(h: com.ditchoom.sansio.testkit.MachineHarness) {
        h.room(1 shl 16)
        h.feed(serverFrame(8, closePayload(1000)).buffer())
        h.finish()
    }

    private companion object {
        const val FLOOD = 200
        const val PINGS = 1000
    }
}
