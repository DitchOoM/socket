package com.ditchoom.quic.quiche.core.testing

import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The client end of a loopback UDP echo, one datagram in flight. UDP may lose a datagram on either leg (a loaded host's
 * kernel drops on loopback too), so no wait is unbounded: an echo not back within [bound] is sent again, up to
 * [attempts] sends, and then the round trip fails as [EchoLost].
 *
 * Each datagram carries its sequence number and attempt. An echo of an earlier sequence is late and dropped; an echo of
 * an earlier attempt of the awaited one ends the round trip but is printed as held: it was not lost, it came back at
 * least [bound] late, after the next attempt was sent.
 *
 * The channel is made by [connectedTo], never by an unbound `connect`: macOS takes the local port of an unbound client from a
 * range that includes the echo's own (1 pair in 20,000 measured), and a client whose address is its echo's answers itself with
 * no loop in the path (run 51832315917: 22,000 round trips, 0 datagrams received by the loop).
 */
internal class EchoClient(
    private val channel: DatagramChannel,
    private val bound: Duration = 500.milliseconds,
    private val attempts: Int = 20,
) : AutoCloseable {
    private val selector = Selector.open()
    private val out = ByteBuffer.allocateDirect(DATAGRAM_BYTES)
    private val back = ByteBuffer.allocateDirect(MAX_DATAGRAM_BYTES)
    private var sequence = 0L

    /** Datagrams written, every attempt counted. */
    var sent = 0L
        private set

    /** Echoes read, late ones included. */
    var received = 0L
        private set

    /** Datagrams sent again because no echo came back within [bound]. */
    var resent = 0L
        private set

    /** Echoes of a sequence already answered, dropped. */
    var late = 0L
        private set

    /** Round trips answered by an echo of an attempt before the last one sent. */
    var held = 0L
        private set

    init {
        check(channel.isConnected) { "the echo client's channel is connected to the echo" }
        check(channel.localAddress != channel.remoteAddress) {
            "the echo client's own address ${channel.localAddress} is its echo's: every datagram it sends it receives itself, the loop sees none"
        }
        channel.configureBlocking(false)
        channel.register(selector, SelectionKey.OP_READ)
    }

    /** [times] round trips, in order; [EchoWindow.Resent] counts the datagrams that had to be sent again. */
    fun echoes(times: Int): EchoWindow {
        val before = resent
        repeat(times) { roundTrip() }
        val again = resent - before
        return if (again == 0L) EchoWindow.Clean else EchoWindow.Resent(again)
    }

    private fun roundTrip() {
        val awaited = ++sequence
        for (attempt in 0 until attempts) {
            send(awaited, attempt)
            when (val answer = await(awaited)) {
                is Answer.Echoed -> {
                    if (answer.attempt < attempt) {
                        held++
                        println(
                            "[echo] #$awaited: attempt ${answer.attempt}'s echo came back after attempt $attempt was sent: held $bound or more, not lost",
                        )
                    }
                    return
                }
                is Answer.Nothing -> if (attempt + 1 < attempts) resent++
            }
        }
        throw EchoLost(awaited, attempts, bound, this)
    }

    private fun send(
        sequence: Long,
        attempt: Int,
    ) {
        out.clear()
        out.putLong(0, sequence).putInt(Long.SIZE_BYTES, attempt)
        // Non-blocking: a full send buffer takes nothing, which is a datagram lost here; the bound sends it again.
        channel.write(out)
        sent++
    }

    private fun await(awaited: Long): Answer {
        val until = System.nanoTime() + bound.inWholeNanoseconds
        while (true) {
            val left = until - System.nanoTime()
            if (left <= 0) return Answer.Nothing
            selector.select((left + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI)
            selector.selectedKeys().clear()
            while (true) {
                back.clear()
                if (channel.read(back) <= 0) break
                received++
                val sequence = back.getLong(0)
                if (sequence == awaited) return Answer.Echoed(back.getInt(Long.SIZE_BYTES))
                late++
            }
        }
    }

    override fun close() {
        selector.close()
    }

    override fun toString(): String = "client sent $sent ($resent again), received $received ($late late, $held held)"

    private sealed interface Answer {
        class Echoed(
            val attempt: Int,
        ) : Answer

        data object Nothing : Answer
    }

    companion object {
        /**
         * [channel], connected to the echo at [echo] from a port the kernel gives only to a socket of that address that the echo does
         * not hold: bound to the echo's own (loopback) address first, an address in use is refused, where an unbound connect picks
         * from every port and may pick the echo's.
         */
        fun connectedTo(
            channel: DatagramChannel,
            echo: InetSocketAddress,
        ): DatagramChannel = channel.bind(InetSocketAddress(echo.address, 0)).connect(echo)

        const val DATAGRAM_BYTES = 1200
        private const val MAX_DATAGRAM_BYTES = 1500
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** Whether a run of echo round trips sent any datagram again: a gate measures only a [Clean] one. */
internal sealed interface EchoWindow {
    data object Clean : EchoWindow

    data class Resent(
        val datagrams: Long,
    ) : EchoWindow
}

/** No echo of datagram [sequence] came back for any of [attempts] sends, each awaited for [bound]. */
internal class EchoLost(
    val sequence: Long,
    val attempts: Int,
    val bound: Duration,
    client: EchoClient,
) : AssertionError("no echo of datagram #$sequence after $attempts sends, each awaited $bound: $client")
