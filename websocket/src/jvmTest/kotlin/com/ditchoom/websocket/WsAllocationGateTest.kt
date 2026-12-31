package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Steady state allocates nothing: messages in (offered in place, or inflated), messages out (framed, masked, deflated),
 * pings answered. Run under C2 (`jvmTest`) and under C1 only (`jvmTestC1`), so a pass does not lean on escape analysis.
 * Each figure is the least of [ROUNDS] rounds: a JIT compile request charges the measuring thread a few bytes once.
 */
class WsAllocationGateTest {
    /** Reads every byte, sends [reply] when [replies]; allocates nothing. */
    private class Quiet(
        private val reply: PlatformBuffer,
    ) : Machine {
        var replies = false
        var received = 0L
        var owed = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            received += b.remaining()
            b.position(b.limit())
            if (mark == Mark.EndOfMessage && replies) owed++
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (owed > 0) {
                owed--
                reply.position(0)
                out.buffer().write(reply)
                out.cut(Mark.EndOfMessage)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private fun bytes(content: ByteArray): PlatformBuffer =
        BufferFactory.managed().allocate(content.size.bytes).also {
            it.writeBytes(content, 0, content.size)
            it.resetForRead()
        }

    private fun open(
        compression: WsCompression,
        extensions: String,
        reply: PlatformBuffer,
        base: WsRequest = WsRequest("example.com", "/"),
    ): Pair<MachineHarness, Quiet> {
        val quiet = Quiet(reply)
        val request = base.withCompression(compression)
        val carrier =
            WsCarrier(
                quiet,
                request,
                WsCloseCode.Decoder,
                Limits.Default.maxMessageBytes.inWholeBytes,
                1L shl 24,
                BufferFactory.managed(),
                SeededRandomSource(1),
                com.ditchoom.sansio.LaneWake {
                },
            )
        val h = MachineHarness(carrier, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        h.feed(switching(h.written(), extensions))
        quiet.replies = true
        return h to quiet
    }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Least bytes allocated per message over [ROUNDS] rounds of [PER_ROUND] messages each. */
    private fun bytesPerMessage(
        h: MachineHarness,
        frame: PlatformBuffer,
    ): Double {
        val self = Thread.currentThread().id

        fun once() {
            frame.position(0)
            h.feed(frame)
            h.room(1 shl 20)
            h.discardOutput()
        }
        repeat(WARMUP) { once() }
        var least = Long.MAX_VALUE
        repeat(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(self)
            repeat(PER_ROUND) { once() }
            least = minOf(least, threads.getThreadAllocatedBytes(self) - before)
        }
        return least.toDouble() / PER_ROUND
    }

    @Test
    fun plainEchoAndPingAllocateNothing() {
        val payload = ByteArray(1024) { (it * 31).toByte() }
        val (h, quiet) = open(WsCompression.Off, "", bytes(payload))
        val frame = bytes(serverFrame(2, payload) + serverFrame(9, byteArrayOf(1, 2, 3)))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, plain echo + ping")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun strictTextCheckAllocatesNothing() {
        val payload = "hello, wörld ".repeat(64).encodeToByteArray()
        val (h, quiet) = open(WsCompression.Off, "", bytes(ByteArray(8)))
        val frame = bytes(serverFrame(1, payload))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, text checked as UTF-8")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun textWithACharacterSplitAcrossFramesAllocatesNothing() {
        // 2-, 3- and 4-byte characters, each cut in the middle by a fragment boundary: the pending bytes ride the validator's shared
        // states, so checking a piece (Utf8Window.validate) costs no byte, whatever the content.
        val text = "h\u00E9llo \u20AC\u20AC \uD83D\uDE00 w\u00F6rld ".repeat(40).encodeToByteArray()
        val (h, quiet) = open(WsCompression.Off, "", bytes(ByteArray(8)))
        val cut = text.indexOfFirst { it == 0xE2.toByte() } + 1
        val frame = bytes(serverFrame(1, text.copyOf(cut), fin = false) + serverFrame(0, text.copyOfRange(cut, text.size)))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, text split inside a character")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun largeTextOfWideCharactersAllocatesNothing() {
        val text = "\u65E5\u672C\u8A9E\uD83D\uDE00".repeat(4096).encodeToByteArray()
        val (h, quiet) = open(WsCompression.Off, "", bytes(ByteArray(8)))
        val frame = bytes(serverFrame(1, text))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, ${text.size / 1024} KiB of CJK and emoji checked in place")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun toleratedInvalidUtf8TextAllocatesNothing() {
        // The check is skipped, so text that is not UTF-8 goes through, and the skip costs nothing.
        val payload = ByteArray(1024) { if (it % 7 == 0) 0xC3.toByte() else 0x28 }
        val lenient = WsRequest("example.com", "/").tolerate(WsViolation.InvalidUtf8)
        val (h, quiet) = open(WsCompression.Off, "", bytes(ByteArray(8)), lenient)
        val frame = bytes(serverFrame(1, payload))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, text with the UTF-8 check skipped")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun largeMessageIsParsedInPlaceAndAllocatesNothing() {
        // 64 KiB offered straight from the lent bytes: no copy of the payload, so no allocation, whatever its size.
        val payload = ByteArray(64 * 1024) { (it * 31).toByte() }
        val (h, quiet) = open(WsCompression.Off, "", bytes(ByteArray(8)))
        val frame = bytes(serverFrame(2, payload))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, 64 KiB in one read")
        check(quiet.received > 0)
        h.assertNothingKept()
    }

    @Test
    fun largeMessageCutAcrossReadsAllocatesNothing() {
        // The cut inside the header and inside the payload: the unread tail stays with the link, nothing is copied.
        val payload = ByteArray(64 * 1024) { (it * 31).toByte() }
        val (h, _) = open(WsCompression.Off, "", bytes(ByteArray(8)))
        val wire = serverFrame(2, payload)
        for (cut in intArrayOf(1, 7, 20_000)) {
            val head = bytes(wire.copyOfRange(0, cut))
            val tail = bytes(wire.copyOfRange(cut, wire.size))

            fun once() {
                head.position(0)
                tail.position(0)
                h.feed(head)
                h.feed(tail)
                h.room(1 shl 20)
                h.discardOutput()
            }
            repeat(WARMUP) { once() }
            var least = Long.MAX_VALUE
            val self = Thread.currentThread().id
            repeat(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(self)
                repeat(PER_ROUND) { once() }
                least = minOf(least, threads.getThreadAllocatedBytes(self) - before)
            }
            assertEquals(0L, least / PER_ROUND, "B per message, 64 KiB cut at $cut")
        }
    }

    @Test
    fun fragmentedMessageAllocatesNothing() {
        val payload = ByteArray(1024) { (it * 31).toByte() }
        val (h, _) = open(WsCompression.Off, "", bytes(payload))
        val frame = bytes(serverFrame(2, payload.copyOf(300), fin = false) + serverFrame(0, payload.copyOfRange(300, 1024)))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, fragmented echo")
    }

    @Test
    fun deflatedEchoAllocatesNothing() {
        val text = "the quick brown fox jumps over the lazy dog ".repeat(30).encodeToByteArray()
        val (h, _) =
            open(
                PerMessageDeflate.Default,
                "Sec-WebSocket-Extensions: permessage-deflate; server_no_context_takeover\r\n",
                bytes(text),
            )
        val d = context(BufferFactory.managed()) { newDeflater(6, 15) }
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        d.deflate(bytes(text), out, flush = true)
        val z = ByteArray(out.writeAt - TAIL_LENGTH) { out.buffer[it] }
        d.close()
        val frame = bytes(serverFrame(1, z, rsv1 = true))
        assertEquals(0.0, bytesPerMessage(h, frame), "B per message, deflated echo")
    }

    private companion object {
        const val WARMUP = 30_000
        const val ROUNDS = 8
        const val PER_ROUND = 10_000
    }
}
