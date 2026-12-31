package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.random.Random
import kotlin.test.Test

/**
 * The carrier's permessage-deflate engines next to a floor, in the loop the 2026-12-05 baseline used for the old codec
 * (manual loop, one pinned thread, deflate one message then inflate it): same payload, sizes, takeover on/off, rounds.
 * Runs only when `WSB_OUT` is set. env: WSB_OUT, WSB_ROUNDS, WSB_SECONDS, WSB_CPUS.
 */
class WsDeflateMicro {
    private val sizes = intArrayOf(64, 1024, 64 * 1024, 1024 * 1024)

    @Test
    fun run() {
        val path = System.getenv("WSB_OUT") ?: return println("WsDeflateMicro SKIPPED: set WSB_OUT")
        System.getenv("WSB_CPUS")?.let { cpus ->
            val p = ProcessBuilder("taskset", "-a", "-cp", cpus, ProcessHandle.current().pid().toString()).start()
            check(p.waitFor() == 0) { "taskset failed" }
        }
        val rounds = (System.getenv("WSB_ROUNDS") ?: "5").toInt()
        val seconds = (System.getenv("WSB_SECONDS") ?: "1").toDouble()
        val out = File(path)
        out.parentFile?.mkdirs()
        out.writeText("round\timpl\tctx\tsize\tops\tns_per_op\tbytes_per_op\twire_bytes\n")
        val tm = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        for (round in 0..rounds) {
            for (size in sizes) {
                val payload = textLike(size)
                for (ctx in listOf(false, true)) {
                    for (impl in listOf("carrier", "floor")) {
                        val op: () -> Int = if (impl == "carrier") carrierOp(payload, ctx) else floorOp(payload, ctx)
                        repeat(3) { op() }
                        val budget = (seconds * 1e9).toLong()
                        val a0 = tm.currentThreadAllocatedBytes
                        val t0 = System.nanoTime()
                        var ops = 0L
                        var wire = 0
                        while (System.nanoTime() - t0 < budget || ops < 5) {
                            wire = op()
                            ops++
                        }
                        val ns = (System.nanoTime() - t0) / ops
                        val b = (tm.currentThreadAllocatedBytes - a0) / ops
                        val line = "$round\t$impl\t$ctx\t$size\t$ops\t$ns\t$b\t$wire"
                        println(line)
                        if (round > 0) out.appendText(line + "\n")
                    }
                }
                payload.freeNativeMemory()
            }
        }
    }

    /** The carrier's engines as its frames use them: deflate, strip the tail, inflate with the tail put back. */
    private fun carrierOp(
        payload: PlatformBuffer,
        ctx: Boolean,
    ): () -> Int {
        val d = context(BufferFactory.managed()) { newDeflater(6, 15) }
        val inf = context(BufferFactory.managed()) { newInflater() }
        val z = Growable(BufferFactory.Default, 16 * 1024, Long.MAX_VALUE)
        val msg = Growable(BufferFactory.Default, 16 * 1024, Long.MAX_VALUE)
        val tail = BufferFactory.Default.allocate(TAIL_LENGTH.bytes)
        return {
            payload.position(0)
            z.clear()
            check(d.deflate(payload, z, flush = true))
            if (isTail(z.buffer, z.writeAt - TAIL_LENGTH)) z.writeAt -= TAIL_LENGTH
            if (!ctx) d.reset()
            val wire = z.writeAt
            val view = z.buffer
            view.setLimit(wire)
            view.position(0)
            msg.clear()
            check(inf.inflate(view, msg) == WsInflater.INFLATED)
            tail.resetForWrite()
            tail.writeByte(0)
            tail.writeByte(0)
            tail.writeByte(-1)
            tail.writeByte(-1)
            tail.resetForRead()
            check(inf.inflate(tail, msg) == WsInflater.INFLATED)
            if (!ctx) inf.reset()
            check(msg.writeAt == payload.limit()) { "inflate size ${msg.writeAt}" }
            wire
        }
    }

    /** Floor: JDK zlib on direct buffers, one output buffer each way, nothing allocated per op. */
    private fun floorOp(
        payload: PlatformBuffer,
        ctx: Boolean,
    ): () -> Int {
        val src = ByteBuffer.allocateDirect(payload.limit())
        payload.position(0)
        for (i in 0 until payload.limit()) src.put(payload.readByte())
        val deflated = ByteBuffer.allocateDirect(payload.limit() + 1024)
        val tail = ByteBuffer.allocateDirect(4).put(byteArrayOf(0, 0, -1, -1))
        val inflated = ByteBuffer.allocateDirect(payload.limit() + 64)
        val d = Deflater(6, true)
        val inf = Inflater(true)
        return {
            src.clear()
            deflated.clear()
            d.setInput(src)
            d.deflate(deflated, Deflater.SYNC_FLUSH)
            check(d.needsInput() && deflated.hasRemaining()) { "floor deflate did not drain" }
            if (!ctx) d.reset()
            val wire = deflated.position() - 4
            deflated.flip().limit(wire)
            inflated.clear()
            inf.setInput(deflated)
            while (!inf.needsInput()) inf.inflate(inflated)
            tail.clear()
            inf.setInput(tail)
            while (!inf.needsInput()) inf.inflate(inflated)
            if (!ctx) inf.reset()
            check(inflated.position() == payload.limit()) { "floor inflate size ${inflated.position()}" }
            wire
        }
    }

    private fun textLike(size: Int): PlatformBuffer {
        val words =
            listOf(
                "\"id\":",
                "\"name\":",
                "\"value\":",
                "\"temperature\"",
                "sensor",
                "status",
                "ok",
                "true",
                "false",
                "null",
                "{",
                "}",
                "[",
                "]",
                ",",
                "device-",
                "reading",
                "\"ts\":",
                "1733390000",
                "kitchen",
                "garage",
            )
        val r = Random(size)
        val sb = StringBuilder(size + 32)
        while (sb.length < size) {
            sb.append(words[r.nextInt(words.size)])
            if (r.nextInt(4) == 0) sb.append(r.nextInt(100000))
        }
        val buf = BufferFactory.Default.allocate(size.bytes)
        sb.substring(0, size).encodeToByteArray().let { buf.writeBytes(it, 0, it.size) }
        buf.resetForRead()
        return buf
    }
}
