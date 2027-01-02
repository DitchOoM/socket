@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramReceiver
import com.ditchoom.quic.quiche.core.edge.CoreDatagramChannel
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Round trips of QUIC DATAGRAM frames on [channel], one in flight, against a peer that sends each one back. A DATAGRAM
 * frame is never retransmitted, so a lost one would leave the receive waiting until the idle timeout ended the
 * connection. A watcher thread sends the awaited datagram again when no echo came back within [bound], up to
 * [attempts] sends; the first eight bytes carry the round trip's sequence number, so the echo of one already answered
 * is dropped. A round trip that sent nothing again runs the path a gate measures, plus a stamp and two atomic writes;
 * [since] says whether a window had to.
 */
internal class DatagramEchoes(
    private val channel: DatagramReceiver,
    private val sendOne: (ReadBuffer) -> Unit,
    bytes: Int,
    private val bound: Duration = 500.milliseconds,
    private val attempts: Int = 20,
) : AutoCloseable {
    /** Echoes over a QUIC connection's datagram channel. */
    constructor(
        channel: CoreDatagramChannel,
        bytes: Int,
        bound: Duration = 500.milliseconds,
        attempts: Int = 20,
    ) : this(channel, { datagram -> channel.send(datagram) }, bytes, bound, attempts)

    /** Echoes over a connected UDP socket, the stand-in a script answers. */
    constructor(
        channel: OnePeerDatagramChannel,
        bytes: Int,
        bound: Duration = 500.milliseconds,
        attempts: Int = 20,
    ) : this(channel, { datagram -> channel.send(datagram) }, bytes, bound, attempts)

    private val payload = filled(bytes)
    private val again = filled(bytes)

    /** The sequence number of the round trip in flight, or of the last one answered. */
    private val awaited = AtomicLong(0L)
    private val answered = AtomicLong(0L)
    private val resent = AtomicLong(0L)
    private val late = AtomicLong(0L)
    private val watcher = Thread(::watch, "datagram-echo-watcher").apply { isDaemon = true }

    /** Where a resend runs: off the caller's thread and the loop's, and only when one is due. */
    private val resends = CoroutineScope(Dispatchers.Default + SupervisorJob())

    init {
        check(bytes >= Long.SIZE_BYTES) { "a datagram carries its eight-byte sequence number" }
        watcher.start()
    }

    /** One round trip. */
    suspend fun echo() {
        val sequence = awaited.get() + 1
        payload[0] = sequence
        payload.position(0)
        awaited.set(sequence)
        sendOne(payload)
        while (true) {
            when (val result = channel.receiveCopied()) {
                is CopiedReceive.Received -> {
                    val back = result.datagram.payload
                    val echoed = back.getLong(back.position())
                    back.freeIfNeeded()
                    if (echoed == sequence) {
                        answered.set(sequence)
                        return
                    }
                    late.incrementAndGet()
                }
                is CopiedReceive.Closed -> fail("the echo ended early: ${result.end}; $this")
            }
        }
    }

    /** Where a window begins: [since] it compares against this. */
    fun mark(): Long = resent.get()

    /** Whether any datagram was sent again since [mark]. */
    fun since(mark: Long): EchoWindow {
        val again = resent.get() - mark
        return if (again == 0L) EchoWindow.Clean else EchoWindow.Resent(again)
    }

    private fun watch() {
        var watched = 0L
        var sends = 0
        try {
            while (true) {
                Thread.sleep(bound.inWholeMilliseconds)
                val sequence = awaited.get()
                when {
                    sequence == answered.get() -> sends = 0
                    // First seen this look: it has waited less than a bound.
                    sequence != watched -> sends = 0
                    // The same round trip has waited a whole bound since it was last looked at.
                    sends < attempts -> {
                        again[0] = sequence
                        again.position(0)
                        resent.incrementAndGet()
                        resends.launch { sendOne(again) }
                        sends++
                    }
                    // Given up: the idle timeout ends the receive, which fails with this echo's counts.
                    else -> Unit
                }
                watched = sequence
            }
        } catch (stopped: InterruptedException) {
            // Closed.
        }
    }

    override fun close() {
        watcher.interrupt()
        watcher.join(bound.inWholeMilliseconds * 4)
        payload.freeIfNeeded()
        // A resend still in flight holds [again]: it is freed once the last one ended.
        val sending = resends.coroutineContext.job
        sending.invokeOnCompletion { again.freeIfNeeded() }
        resends.cancel()
    }

    override fun toString(): String =
        "${awaited.get()} round trips, ${resent.get()} datagrams sent again, ${late.get()} late echoes dropped"

    private companion object {
        fun filled(bytes: Int): PlatformBuffer =
            BufferPool.io.allocate(bytes.bytes).apply {
                repeat(bytes) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}

/** What a measured window found, after [discarded] windows before it were thrown away for a resend. */
internal class CleanWindow<T>(
    val value: T,
    val discarded: Int,
)

/**
 * Runs [window] until one in which none of [echoes] sent a datagram again, up to [MAX_DISCARDED_WINDOWS] discarded: a
 * resend is an echo the window did not ask for, so nothing measured over it is the path the gate holds.
 */
internal suspend fun <T> cleanWindow(
    echoes: List<DatagramEchoes>,
    window: suspend () -> T,
): CleanWindow<T> {
    var discarded = 0
    while (true) {
        val marks = LongArray(echoes.size) { echoes[it].mark() }
        val value = window()
        if (echoes.indices.all { echoes[it].since(marks[it]) is EchoWindow.Clean }) return CleanWindow(value, discarded)
        discarded++
        println("[datagram echo] a measured window sent a datagram again and was discarded ($discarded): $echoes")
        if (discarded >= MAX_DISCARDED_WINDOWS) fail("every one of $MAX_DISCARDED_WINDOWS measured windows sent a datagram again: $echoes")
    }
}

internal const val MAX_DISCARDED_WINDOWS = 10
