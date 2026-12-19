package com.ditchoom.tcp.internal.seat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The peer resets, or closes, the way a server that aborts or throws does, against a real loopback socket and the seat's reader, with the
 * loop's side stepped by hand: the reader's dispatcher runs only when the test runs it, and the loop's turn ([SeatReader.readable]) is a
 * call the test makes once the kernel has the end ready (a selector says so: a signal, not a delay). Each order the end can meet a read
 * in must end that read as a failure that names the reset, or as the end of the stream. A read that stays waiting is the stall the soak
 * saw: the read waits on a socket the kernel already ended.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeatPeerEndsTests {
    private enum class End { RESET, CLOSE }

    /** One loopback link, a reader over the client's end, and the hand-stepped dispatcher the reader's coroutines run on. */
    private class Rig(
        val how: End,
    ) : AutoCloseable {
        private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client: SocketChannel = SocketChannel.open(listener.localAddress)
        private val peer = listener.accept()
        val chunks = CountingChunks()
        val arms = CountingArms()
        val steps = SteppedDispatcher()
        private val scope = CoroutineScope(steps)
        val seatChannel: NioSeatChannel

        init {
            client.configureBlocking(false)
            seatChannel = NioSeatChannel(client)
        }

        override fun close() {
            client.close()
            peer.close()
            listener.close()
        }

        fun reader(channel: ChannelRead = seatChannel) = SeatReader(channel, chunks, arms)

        fun SeatReader.readAsync(): Deferred<Int> = scope.async { read { EndOfStream() }.limit() }

        /** The peer ends the link; returns once the client's kernel has something ready to read (the reset or the end). */
        fun peerEnds() {
            if (how == End.RESET) peer.setOption(StandardSocketOptions.SO_LINGER, 0)
            peer.close()
            awaitReadable()
        }

        fun awaitReadable() {
            Selector.open().use { selector ->
                client.register(selector, SelectionKey.OP_READ)
                assertTrue(selector.select(10_000) > 0, "the kernel never made the ended socket readable")
            }
        }

        fun peerWrites(text: String) {
            peer.write(ByteBuffer.wrap(text.toByteArray()))
        }

        /** The read ended as a reset or as the end of the stream; never still waiting. */
        fun assertEnded(
            read: Deferred<Int>,
            where: String,
        ) {
            steps.runAll()
            assertTrue(read.isCompleted, "$where ($how): the read is still waiting on a socket the kernel ended")
            val failure = read.getCompletionExceptionOrNull()
            assertNotNull(failure, "$where ($how): the read returned bytes")
            assertTrue(
                failure is EndOfStream ||
                    (failure as? com.ditchoom.transport.TransportException)?.failure is com.ditchoom.transport.TransportFailure.Closed,
                "$where ($how): ended with $failure",
            )
        }
    }

    private fun each(case: Rig.() -> Unit) = End.entries.forEach { how -> Rig(how).use { it.case() } }

    /** (i) The read already waits on the loop when the peer ends; the loop's next turn reads the end. */
    @Test
    fun aReadAlreadyWaitingLearnsThePeerEnded() =
        each {
            val reader = reader()
            val read = with(reader) { readAsync() }
            steps.runAll()
            assertEquals(1, arms.armCount, "the reader asked the loop for read interest")
            assertTrue(!read.isCompleted)
            peerEnds()
            reader.readable()
            assertEnded(read, "waiting")
        }

    /**
     * (ii) The reader's inline read found nothing; before its wait is published the peer ends and the loop takes its turn (the state says
     * nobody waits yet). The wait that follows asks for read interest again, and the turn after that reads the end.
     */
    @Test
    fun aPeerThatEndsBetweenTheEmptyReadAndTheWaitIsFoundWhenTheWaitArms() =
        each {
            var between: () -> Unit = {}
            val hooked =
                ChannelRead { into ->
                    seatChannel.read(into).also {
                        if (it == 0) {
                            val run = between
                            between = {}
                            run()
                        }
                    }
                }
            val reader = reader(hooked)
            between = {
                peerEnds()
                assertEquals(false, reader.readable(), "nobody waits: the loop leaves the end to the reader's next wait")
            }
            val read = with(reader) { readAsync() }
            steps.runAll()
            assertEquals(1, arms.armCount, "the wait after the peer ended asked for read interest")
            // The selector is level-triggered: read interest on a socket with its end ready makes the loop's next turn.
            reader.readable()
            assertEnded(read, "between the empty read and the wait")
        }

    /**
     * (iii) The peer ends after a delivery left read interest on and before the reader took more: the loop's turn finds nobody owed and
     * drops interest without reading; the reader's next read finds the end itself.
     */
    @Test
    fun aPeerThatEndsWhileInterestIsOnAndNobodyWaitsIsFoundByTheNextRead() =
        each {
            val reader = reader()
            val first = with(reader) { readAsync() }
            steps.runAll()
            peerWrites("R")
            awaitReadable()
            reader.readable()
            steps.runAll()
            assertEquals(1, first.getCompleted())
            peerEnds()
            // The turn after the end: no reader waits, so it leaves the channel to the next read.
            reader.readable()
            val second = with(reader) { readAsync() }
            assertEnded(second, "interest on, nobody waiting")
        }

    /** (iv) Every reply came back and the server's BYE with it; then the server ends: the next read ends as a reset or the end. */
    @Test
    fun aPeerThatEndsAfterTheLastReplyAndItsByeEndsTheNextRead() =
        each {
            val reader = reader()
            peerWrites("RB")
            awaitReadable()
            val replies = with(reader) { readAsync() }
            steps.runAll()
            assertTrue(replies.isCompleted, "the replies and the BYE were in the kernel: the read takes them inline")
            assertEquals(2, replies.getCompleted())
            peerEnds()
            val next = with(reader) { readAsync() }
            steps.runAll()
            reader.readable()
            assertEnded(next, "after the BYE")
        }
}
