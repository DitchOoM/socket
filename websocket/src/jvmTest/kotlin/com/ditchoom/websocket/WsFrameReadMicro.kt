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
import java.io.File
import kotlin.test.Test

/**
 * The carrier's frame read path, one server frame in and the message offered in place: small and large, text and binary,
 * with the UTF-8 check on (strict) and skipped (tolerated). Manual loop, one thread, rounds interleaved across the cells,
 * ns per message. Runs only when `WSB_OUT` is set. env: WSB_OUT, WSB_IMPL (a label), WSB_ROUNDS, WSB_SECONDS.
 */
class WsFrameReadMicro {
    private class Quiet : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            b.position(b.limit())
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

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

    private fun open(request: WsRequest): MachineHarness {
        val carrier =
            WsCarrier(
                Quiet(),
                request.withCompression(WsCompression.Off),
                WsCloseCode.Decoder,
                Limits.Default.maxMessageBytes.inWholeBytes,
                1L shl 24,
                BufferFactory.managed(),
                SeededRandomSource(1),
                com.ditchoom.sansio.LaneWake { },
            )
        val h = MachineHarness(carrier, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        h.feed(switching(h.written(), ""))
        return h
    }

    @Test
    fun run() {
        val path = System.getenv("WSB_OUT") ?: return println("WsFrameReadMicro SKIPPED: set WSB_OUT")
        val impl = System.getenv("WSB_IMPL") ?: "new"
        val rounds = (System.getenv("WSB_ROUNDS") ?: "3").toInt()
        val seconds = (System.getenv("WSB_SECONDS") ?: "1").toDouble()
        val out = File(path)
        out.parentFile?.mkdirs()
        if (!out.exists()) out.writeText("impl\tround\tkind\tsize\tpolicy\tops\tns_per_msg\n")
        val strict = WsRequest("example.com", "/")
        val tolerated = strict.tolerate(WsViolation.InvalidUtf8)
        val policies = listOf("strict" to strict, "tolerated" to tolerated)
        val cells =
            buildList {
                for (size in intArrayOf(64, 64 * 1024)) {
                    for (kind in listOf("text", "binary")) {
                        for ((policy, request) in policies) add(Cell(kind, size, policy, open(request), frameOf(kind, size)))
                    }
                }
            }
        for (round in 0..rounds) {
            for (cell in cells) {
                repeat(2_000) { cell.once() }
                val budget = (seconds * 1e9).toLong()
                val t0 = System.nanoTime()
                var ops = 0L
                while (System.nanoTime() - t0 < budget) {
                    repeat(1_000) { cell.once() }
                    ops += 1_000
                }
                val ns = (System.nanoTime() - t0).toDouble() / ops
                val line = "$impl\t$round\t${cell.kind}\t${cell.size}\t${cell.policy}\t$ops\t${"%.2f".format(ns)}"
                println(line)
                if (round > 0) out.appendText(line + "\n")
            }
        }
    }

    private fun frameOf(
        kind: String,
        size: Int,
    ): PlatformBuffer {
        val payload =
            if (kind == "text") {
                val unit = "hello, wörld ".encodeToByteArray()
                ByteArray(size) { unit[it % unit.size] }.also { fixTail(it) }
            } else {
                ByteArray(size) { (it * 31).toByte() }
            }
        return bytes(serverFrame(if (kind == "text") 1 else 2, payload))
    }

    /** Ends the text on a whole character: the ASCII byte the repeat of the unit's first byte gives. */
    private fun fixTail(b: ByteArray) {
        var i = b.size - 1
        while (i >= 0 && (b[i].toInt() and 0x80) != 0) b[i--] = 'x'.code.toByte()
    }

    private inner class Cell(
        val kind: String,
        val size: Int,
        val policy: String,
        private val h: MachineHarness,
        private val frame: PlatformBuffer,
    ) {
        fun once() {
            frame.position(0)
            h.feed(frame)
            h.room(1 shl 20)
            h.discardOutput()
        }
    }
}
