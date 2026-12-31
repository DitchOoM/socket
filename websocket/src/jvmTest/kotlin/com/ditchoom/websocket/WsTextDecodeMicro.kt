package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.Utf8Checker
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test

/**
 * What the proof saves on the text path: a text message's bytes are checked once by the carrier ([Utf8Checker], in place, as they arrive),
 * then decoded to a String. `revalidate` decodes with the strict read, which validates the bytes a second time; `proof` decodes with the
 * buffer library's [com.ditchoom.buffer.Utf8Checked] and validates nothing. Both cells run the check, so the difference is the second pass.
 * ASCII, mixed and CJK text at 128 B, 4 KiB and 64 KiB. Manual loop, one thread, cells interleaved inside a JVM, ns and bytes allocated
 * per message. Runs only when `WSB_OUT` is set. env: WSB_OUT, WSB_IMPL (a label), WSB_ROUNDS, WSB_SECONDS.
 */
class WsTextDecodeMicro {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0

    private fun content(
        name: String,
        size: Int,
    ): PlatformBuffer {
        val unit =
            when (name) {
                "ascii" -> "the quick brown fox jumps over the lazy dog "
                "mixed" -> "h\u00E9llo w\u00F6rld \u20AC5 \uD83D\uDE00 ok "
                else -> "\u65E5\u672C\u8A9E\u306E\u30C6\u30AD\u30B9\u30C8\u3067\u3059"
            }.encodeToByteArray()
        val out = ByteArray(size)
        var i = 0
        while (i < size) {
            // Whole characters only: stop the unit where the next character would not fit.
            var n = 0
            while (n < unit.size && i + n < size) n++
            var cut = n
            while (cut > 0 && cut < unit.size && (unit[cut].toInt() and 0xC0) == 0x80) cut--
            if (cut == 0) break
            unit.copyInto(out, i, 0, cut)
            i += cut
        }
        val used = i
        val buffer = BufferFactory.managed().allocate(used.bytes)
        buffer.writeBytes(out, 0, used)
        buffer.resetForRead()
        return buffer
    }

    private inner class Cell(
        val content: String,
        val size: Int,
        val variant: String,
        val buffer: PlatformBuffer,
    ) {
        private val checker = Utf8Checker()
        private val n = buffer.remaining()

        fun once() {
            buffer.position(0)
            checker.reset()
            check(checker.check(buffer, 0, n))
            val text =
                if (variant == "proof") {
                    checker.prove(onValid = { buffer.readText(it) }, onIncomplete = { error("open") })
                } else {
                    buffer.readText(n, Utf8.Strict)
                }
            sink += text.length
        }
    }

    @Test
    fun run() {
        val path = System.getenv("WSB_OUT") ?: return println("WsTextDecodeMicro SKIPPED: set WSB_OUT")
        val impl = System.getenv("WSB_IMPL") ?: "new"
        val rounds = (System.getenv("WSB_ROUNDS") ?: "3").toInt()
        val seconds = (System.getenv("WSB_SECONDS") ?: "1").toDouble()
        val out = File(path)
        out.parentFile?.mkdirs()
        if (!out.exists()) out.writeText("impl\tround\tcontent\tsize\tvariant\tops\tns_per_msg\tbytes_per_msg\n")
        val cells =
            buildList {
                for (c in listOf("ascii", "mixed", "cjk")) {
                    for (size in intArrayOf(128, 4096, 65536)) {
                        val buffer = content(c, size)
                        for (v in listOf("revalidate", "proof")) add(Cell(c, size, v, buffer.also { it.position(0) }))
                    }
                }
            }
        val self = Thread.currentThread().id
        for (round in 0..rounds) {
            for (cell in cells) {
                repeat(2_000) { cell.once() }
                val budget = (seconds * 1e9).toLong()
                val a0 = threads.getThreadAllocatedBytes(self)
                val t0 = System.nanoTime()
                var ops = 0L
                while (System.nanoTime() - t0 < budget) {
                    repeat(100) { cell.once() }
                    ops += 100
                }
                val ns = (System.nanoTime() - t0).toDouble() / ops
                val bytes = (threads.getThreadAllocatedBytes(self) - a0).toDouble() / ops
                val nsText = "%.1f".format(ns)
                val bytesText = "%.0f".format(bytes)
                val line = "$impl\t$round\t${cell.content}\t${cell.size}\t${cell.variant}\t$ops\t$nsText\t$bytesText"
                println(line)
                if (round > 0) out.appendText(line + "\n")
            }
        }
        check(sink != Int.MIN_VALUE)
    }
}
