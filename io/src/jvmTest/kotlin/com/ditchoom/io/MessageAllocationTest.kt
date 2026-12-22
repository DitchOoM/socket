@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.MessageChannel
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.message.MessagePiece
import com.ditchoom.io.message.MessagePieces
import com.ditchoom.io.message.MessageSends
import com.ditchoom.io.message.ReceivedMessage
import com.ditchoom.io.message.SendsOver
import com.ditchoom.io.message.asStream
import com.ditchoom.io.message.readEach
import com.ditchoom.io.message.receive
import com.ditchoom.io.message.send
import com.ditchoom.io.message.sendPieces
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * A piece of a message costs nothing: reading a message whose pieces are there (lending the message, each piece and ending both leases),
 * sending a message, and reading and writing a channel as a stream allocate 0 B per piece on the calling thread. Runs in
 * `jvmAllocationTest` and, with C2 off where nothing is scalar-replaced, in `jvmAllocationC1Test`.
 */
class MessageAllocationTest {
    private inline fun leastBytes(round: () -> Unit): Long {
        repeat(WARM_UP) { round() }
        return AllocationWindows.smallestOf { repeat(ROUNDS) { round() } } / ROUNDS
    }

    /** Endless pieces: the same buffer, rewound, in four-piece messages (More, More, More, End). */
    private class Endless(
        private val bytes: ReadBuffer,
    ) : MessagePieces<Unit> {
        private val piece = MessagePiece(Unit)
        private var index = 0

        override fun now(): Any {
            bytes.position(0)
            index = (index + 1) and 3
            return piece.set(Unit, bytes, if (index == 0) Boundary.End else Boundary.More)
        }

        override suspend fun next(deadline: Duration): Any = error("a piece is always there")

        override fun stop(reason: End.Overrun) = Unit
    }

    private class Sink : MessageSends<Unit> {
        override val memory: BufferFactory get() = BufferFactory.Default
        override val over = SendsOver()

        override fun pieceNow(
            kind: Unit,
            bytes: ReadBuffer,
            boundary: Boundary,
        ): Any {
            bytes.position(bytes.limit())
            return Unit
        }

        override suspend fun pieceWaiting(
            kind: Unit,
            bytes: ReadBuffer,
            boundary: Boundary,
            deadline: Duration,
        ): Any = error("a piece is always taken at once")

        override fun abandon() = Unit
    }

    private class Channel(
        private val view: ReceivedMessage<Unit>,
        override val peerMax: MessageLimit,
    ) : MessageChannel<Unit, NoCode> {
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val writePolicy: Deadline = Deadline.UntilClosed
        override val maxMessage: MessageLimit = MessageLimit.Default

        @InternalIoApi
        override val scopedMessages: ReceivedMessage<Unit> = view

        @InternalIoApi
        override val scopedMessageSends: MessageSends<Unit> = Sink()

        override suspend fun closeWrite(): Outcome<Unit> = Outcome.Ok

        override fun reset(code: NoCode) = Unit
    }

    private fun channel(max: MessageLimit = MessageLimit.Default): Channel {
        val bytes = BufferFactory.Default.allocate(MESSAGE.bytes)
        repeat(MESSAGE) { bytes.writeByte(1) }
        bytes.resetForRead()
        return Channel(ReceivedMessage(Endless(bytes), MessageLimit.Default), max)
    }

    @Test
    fun readingAMessageAPieceAtATimeAllocatesNothing() =
        runBlocking {
            val channel = channel()
            var sum = 0
            val least =
                leastBytes {
                    channel.receive { readEach { sum += remaining } }.fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a 4-piece message read allocated $least B on the calling thread")
        }

    @Test
    fun sendingAMessageAllocatesNothing() =
        runBlocking {
            val channel = channel(MessageLimit.Default)
            val payload = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { payload.writeByte(2) }
            val least =
                leastBytes {
                    payload.position(0)
                    channel.send(Unit, payload).fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a send allocated $least B on the calling thread")
        }

    @Test
    fun readingAChannelAsAStreamAllocatesNothingPerPiece() =
        runBlocking {
            val stream = channel().asStream(Unit)
            var sum = 0
            val least =
                leastBytes {
                    stream
                        .read {
                            sum += remaining
                            skip()
                        }.fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a stream read over a message channel allocated $least B on the calling thread")
        }

    @Test
    fun writingToAChannelAsAStreamAllocatesNothingPerPiece() =
        runBlocking {
            val stream = channel(MessageLimit.Default).asStream(Unit)
            val payload = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { payload.writeByte(3) }
            val least =
                leastBytes {
                    payload.position(0)
                    stream.write(payload).fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a stream write over a message channel allocated $least B on the calling thread")
        }

    /**
     * MEASURED, not gated: building a message from pieces allocates a piece writer and continuations per message. Reported so the number
     * is visible; it is the known cost of `sendPieces` and is left as it is for now.
     */
    @Test
    fun sendPiecesBytesPerMessageAreMeasuredAndReported() =
        runBlocking {
            val channel = channel(MessageLimit.Default)
            val payload = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { payload.writeByte(4) }
            val least =
                leastBytes {
                    payload.position(0)
                    channel
                        .sendPieces(Unit) {
                            more(payload).fold({ }, { error("$it") })
                            payload.position(0)
                            end(payload).fold({ }, { error("$it") })
                        }.fold({ }, { error("$it") })
                }
            println("MEASURED sendPieces (2 pieces): $least B per message on the calling thread (not gated)")
        }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 200
        const val MESSAGE = 512
    }
}
