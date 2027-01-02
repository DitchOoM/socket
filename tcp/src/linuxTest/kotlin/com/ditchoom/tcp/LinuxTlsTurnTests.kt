@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testshared.longestRowOfReads
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A TLS connection whose socket always has bytes, or room, lets the other coroutines of its caller's thread run: before a read, at every
 * [InlineRun.LONGEST]th one and at as many pieces from the socket, and after a write's whole message, never between two of its records. A call
 * that waits lets them run too, so the number of their turns holds on a machine of any speed.
 */
class LinuxTlsTurnTests {
    private fun turnsBeside(
        handler: suspend TcpConnection.() -> Unit,
        work: suspend TcpEngine.() -> Unit,
        atLeast: Int,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        withTlsServer(LinuxTlsTurnTests::class, handler = handler) { port ->
            val transport = TransportConfig.Default.leaked()
            val client =
                LinuxEngine.Epoll.client(
                    TcpConfig.client(transport.withIo(transport.io.withReadBufferSize(ROOM.bytes)), tls = TlsConfig.Insecure),
                )
            client.open(Dial("127.0.0.1", port))
            var turns = 0
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                val other =
                    launch {
                        while (true) {
                            turns++
                            yield()
                        }
                    }
                yield()
                client.work()
                other.cancelAndJoin()
            }
            client.abort()
            assertTrue(turns >= atLeast, "the other coroutine had $turns turns, and $atLeast at least were its own")
        }
    }

    @Test
    fun aReaderOfAStreamThatAlwaysHasBytes() {
        turnsBeside(
            handler = {
                writeAll(TOTAL)
                echoUntilEnd()
            },
            work = {
                var left = TOTAL
                while (left > 0) {
                    val got = readBuffer(30.seconds)
                    left -= got.remaining()
                    got.freeIfNeeded()
                }
            },
            // A read's room grows to twice its size at most.
            atLeast = TOTAL / (2 * ROOM) / InlineRun.LONGEST - 1,
        )
    }

    @Test
    fun aWriterOfSmallMessagesTheSocketAlwaysTakes() =
        turnsBeside(
            handler = { while (true) readBuffer(30.seconds).freeIfNeeded() },
            work = { repeat(MESSAGES) { writeAll(10) } },
            atLeast = MESSAGES / InlineRun.LONGEST - 1,
        )

    /** One record brings many messages: the calls of the reader count, not the pieces from the socket. */
    @Test
    fun aReaderOfMessagesThatOneRecordBrought() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(
                LinuxTlsTurnTests::class,
                handler = {
                    writeAll(MESSAGES)
                    echoUntilEnd()
                },
            ) { port ->
                val client = LinuxEngine.Epoll.client(TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure))
                client.open(Dial("127.0.0.1", port))
                val longest = withContext(Dispatchers.Default.limitedParallelism(1)) { client.longestRowOfReads(MESSAGES) }
                client.abort()
                assertTrue(longest <= InlineRun.LONGEST, "$longest reads in a row with no turn for the others")
            }
        }

    /** A socket with room for everything. */
    private class RoomySink : GatherSink {
        lateinit var writer: PackingWriter

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            first.buffer.position(first.buffer.limit())
            writer.gatherDone(first.unsent.toLong())
        }

        override fun takenCancelled() = Unit
    }

    /** A message goes to the socket in several sends, each through the seat's kind of writer. While there is room, none of them lets a cancel in. */
    @Test
    fun aWriterThatAlwaysFindsRoomIsNotCancelledInsideAMessage() =
        runTest {
            val pair = TlsPair()
            val byte = BufferFactory.deterministic().allocate(1.bytes)
            val message = BufferFactory.deterministic().allocate(LONG_MESSAGE.bytes)
            try {
                pair.shakeHands()
                val sink = RoomySink()
                val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
                var sends = 0
                pair.clientWire.beforeSend = {
                    sends++
                    byte.resetForWrite()
                    byte.writeByte(1)
                    byte.resetForRead()
                    writer.write(byte)
                    true
                }
                var whole = 0
                val writing =
                    launch {
                        repeat(LONG_MESSAGES) {
                            message.position(message.limit())
                            message.resetForRead()
                            pair.client.write(message, Duration.INFINITE)
                            whole++
                        }
                    }
                launch { writing.cancel() }.join()
                writing.join()
                assertEquals(0, pair.clientWire.cuts, "cut after $whole whole messages and $sends sends, though the socket had room")
                assertEquals(LONG_MESSAGES, whole)
                assertTrue(sends > 2 * InlineRun.LONGEST, "$sends sends are too few to meet a turn inside a message")
            } finally {
                byte.freeNativeMemory()
                message.freeNativeMemory()
                pair.release()
            }
        }

    private suspend fun TcpConnection.writeAll(size: Int) = engine.writeAll(size)

    private suspend fun TcpEngine.writeAll(size: Int) {
        val message = BufferFactory.deterministic().allocate(size.bytes)
        try {
            message.position(size) // what it holds does not matter
            message.resetForRead()
            writeOrThrow(message, Duration.INFINITE)
        } finally {
            message.freeNativeMemory()
        }
    }

    private companion object {
        const val ROOM = 1_024
        const val TOTAL = 4 * 1024 * 1024
        const val MESSAGES = 1_000
        const val LONG_MESSAGE = 200 * 1024
        const val LONG_MESSAGES = 50
    }
}
