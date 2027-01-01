@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h2.H2ServerSettings
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.io.chunk.KeptMemory
import com.ditchoom.io.read
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What uploads that no handler reads cost an HTTP/2 server connection: their octets, wherever the client put them. */
class UnreadUploadsTest {
    /** 20 uploads of 8 pieces of 256 octets, each piece in a read buffer that an upload which is read fills but for that. */
    @Test
    fun unreadUploadsTakeTheirOwnSizeAndTheOneThatIsReadGoesOn() = unreadBesideALiveOne(uploads = 20, rounds = 160, octets = 256, 4096)

    /**
     * A client that sends many small messages at once, in its windows, to a handler that answers before it reads them: the answer needs the
     * client's credit, which comes on the connection whose pieces wait for that handler.
     */
    @Test
    fun manySmallMessagesDoNotStopTheCreditThatTheirHandlerWaitsFor() =
        runTest {
            UnreadUploads(this, small, tight, READS, answersFirst = 100_000).connected { client ->
                val live = client.upload()
                val chatty = client.upload()
                repeat(MESSAGES) { client.sends(data(chatty, 20)) }
                client.sends(more(chatty, 100_000))
                assertEquals(1, answered, "the handler waits for credit that lies unread behind the messages it did not come to yet")
                assertEquals(MESSAGES * 20L, late, "then it read them all")
                client.sends(data(live, 1000))
                assertEquals(1000, this.live)
            }
        }

    /** The same messages to a handler that does not read stop no other upload of the connection. */
    @Test
    fun anUploadOfManySmallMessagesThatIsNotReadStopsNoOther() =
        runTest {
            UnreadUploads(this, small, tight, READS).connected { client ->
                val live = client.upload()
                val chatty = client.upload()
                repeat(MESSAGES) {
                    client.sends(data(chatty, 20) + data(live, 100))
                    assertEquals((it + 1) * 100L, this.live, "message $it: the upload that is read stands still")
                }
                client.readsAll(MESSAGES * 20L)
            }
        }

    /**
     * A reader that is behind and catches up now and then, however few octets it asks for, gets every octet in order, with nothing sent to
     * push out what was joined; the end comes after the last; and the connection's credit comes back once, whether the upload ended or was reset.
     */
    @Test
    fun joinedMessagesComeInOrderAndTheirCreditComesBackOnce() =
        runTest {
            for (seed in 1..6) joined(Random(seed), "seed $seed")
        }

    private suspend fun TestScope.joined(
        random: Random,
        which: String,
    ) {
        val turns = Channel<Int>(Channel.UNLIMITED)
        val sent = ByteLog()
        val got = ByteLog()
        val ends = ArrayList<Any>()
        UnreadUploads(this, small, tight, READS, reader = {
            for (most in turns) {
                // One that waits for more holds what it has: what was sent must come to it all the same.
                val over =
                    request.body
                        .read(atLeast = minOf(most, sent.size - got.size).coerceAtLeast(1)) {
                            while (remaining > 0) got.add(readByte())
                        }.fold({ null }, { it })
                if (over != null) {
                    ends += over
                    break
                }
            }
        }).connected { client ->
            repeat(8) { round ->
                val live = if (round == 0) client.upload() else 1
                val stream = client.upload()
                got.clear()
                ends.clear()
                sent.clear()
                repeat(900) {
                    val size = if (random.nextInt(50) == 0) 1100 else 1 + random.nextInt(24)
                    val message = ByteArray(size) { at -> (sent.size + at).toByte() }
                    if (said.of(0) < message.size + 1000) return@repeat
                    sent.add(message)
                    client.sends(data(stream, message))
                    if (random.nextInt(100) == 0) repeat(random.nextInt(60)) { turns.send(1 + random.nextInt(2000)) }
                }
                client.sends(data(live, 10))
                testScheduler.runCurrent()
                if (round % 2 == 0) {
                    // Read all there is, one octet at least each time: whatever was joined must have been handed up by then.
                    var before = -1
                    while (got.size > before) {
                        before = got.size
                        repeat(50) { turns.send(1) }
                        testScheduler.runCurrent()
                    }
                    assertOctets(sent, got, "$which, round $round: what was sent is there without anything after it")
                    while (turns.tryReceive().isSuccess) Unit
                    client.sends(data(stream, ByteArray(3) { 7 }, ends = true))
                    repeat(3) { turns.send(1) }
                    testScheduler.runCurrent()
                    assertOctets(sent + byteArrayOf(7, 7, 7), got, "$which, round $round")
                } else {
                    client.sends(reset(stream))
                    var before = -1
                    while (ends.isEmpty() && got.size > before) {
                        before = got.size
                        repeat(50) { turns.send(1) }
                        testScheduler.runCurrent()
                    }
                    assertOctets(sent.first(got.size), got, "$which, round $round: of a reset upload what is read is in order")
                }
                assertEquals(1, ends.size, "$which, round $round: the end is told")
                while (turns.tryReceive().isSuccess) Unit
                assertTrue(said.of(0) in 32_000..65_535, "$which, round $round: the client may send ${said.of(0)} of 65535")
            }
        }
        turns.close()
    }

    /** The octets of a side of the test, in one array that grows: a list of boxed bytes cost a box and a list slot each, 2 million of them a run. */
    private class ByteLog {
        private var bytes = ByteArray(INITIAL)
        var size = 0
            private set

        fun add(more: ByteArray) {
            if (size + more.size > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + more.size))
            more.copyInto(bytes, size)
            size += more.size
        }

        fun add(one: Byte) {
            if (size == bytes.size) bytes = bytes.copyOf(size * 2)
            bytes[size++] = one
        }

        fun clear() {
            size = 0
        }

        fun first(count: Int) = ByteLog().also { it.add(bytes.copyOf(count)) }

        operator fun plus(more: ByteArray) =
            ByteLog().also {
                it.add(bytes.copyOf(size))
                it.add(more)
            }

        fun sameAs(other: ByteLog) = size == other.size && (0 until size).none { bytes[it] != other.bytes[it] }

        override fun toString() = "$size octets"
    }

    private fun assertOctets(
        expected: ByteLog,
        actual: ByteLog,
        message: String,
    ) = assertTrue(expected.sameAs(actual), "$message (expected $expected, got $actual)")

    private companion object {
        /** Far more than a link of these windows may have pieces: 60,000 octets of the 65,535. */
        const val MESSAGES = 3000
        const val INITIAL = 1 shl 16
    }
}

/** The smallest read buffer whose numbers are those of the default one, and a window of 64 KiB for two uploads. */
private const val READS = 16_384L
private val small = H2ServerSettings.Default.withConnectionWindow(65_535.bytes).withMaxConcurrentStreams(2)
private val tight = ServerLimits.Default.withUnreadBody(65_535.bytes)

/** [rounds] read buffers of [readBuffer] octets: [octets] of one of [uploads] nobody reads, in turn, and the rest of one that is read. */
internal fun unreadBesideALiveOne(
    uploads: Int,
    rounds: Int,
    octets: Int,
    readBuffer: Long,
    settings: H2ServerSettings =
        H2ServerSettings.Default.withConnectionWindow(65_535.bytes).withMaxConcurrentStreams(uploads + 1),
) = runTest {
    UnreadUploads(this, settings, tight, readBuffer).connected { client ->
        val rest = readBuffer.toInt() - octets - 2 * UnreadUploads.FRAME
        val live = client.upload()
        val unread = List(uploads) { client.upload() }
        var most = 0L
        repeat(rounds) {
            client.sends(data(unread[it % uploads], octets) + data(live, rest))
            assertEquals((it + 1L) * rest, this.live, "round $it: the upload that is read stands still")
            most = maxOf(most, held())
        }
        val window = settings.connectionWindow.inWholeBytes
        val bound = KeptMemory.linkFor(window, settings.maxConcurrentStreams, readBuffer)
        assertTrue(
            most <= bound,
            "$most bytes hold ${rounds.toLong() * octets} unread octets; $bound is the most a window of $window takes",
        )
        client.readsAll(rounds.toLong() * octets)
    }
}
