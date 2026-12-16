package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.PlatformBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Where every run of the process's I/O pool was taken, and by whom, when the buffer library's `IoBufferPool` is the copy
 * `scripts/PoolTapPatch.java` writes: it calls [taken] with each run it hands out and [given] with each run it takes back,
 * so a run that is out at a class's end has the stack and thread of its take. Only with `quiche.poolOut.tap=true`
 * (`-PpoolTapJar`); every call is a no-op otherwise, and the stock library never calls it.
 */
object PoolTap {
    @JvmField val enabled: Boolean = System.getProperty("quiche.poolOut.tap") == "true"

    private class Key(
        val run: Any,
    ) {
        override fun hashCode(): Int = System.identityHashCode(run)

        override fun equals(other: Any?): Boolean = other is Key && other.run === run
    }

    private class Rec(
        val size: Int,
        val thread: String,
        val takenIn: String,
        val at: Long,
        val where: Throwable,
    )

    private val out = ConcurrentHashMap<Key, Rec>()

    /** Called by the patched pool with every run it hands out. */
    @JvmStatic
    fun taken(run: Any?) {
        if (!enabled || run == null || run.javaClass.simpleName != "IoRun") return
        val size = (run as? PlatformBuffer)?.capacity ?: -1
        out[Key(run)] = Rec(size, Thread.currentThread().name, PoolOutEvidence.currentClass, System.nanoTime(), Throwable())
    }

    /** Called by the patched pool with every run given back. */
    @JvmStatic
    fun given(run: Any?) {
        if (!enabled || run == null) return
        out.remove(Key(run))
    }

    /** The runs out now, grouped by the stack that took them; the runs taken in [endedClass] first. */
    fun holders(endedClass: String): String {
        val now = System.nanoTime()
        val recs = out.values.toList()
        val groups = recs.groupBy { r -> frames(r).take(KEY_FRAMES).joinToString("|") + "#" + r.size }
        val sb = StringBuilder("TAP ${recs.size} runs out by take site ($endedClass ended)\n")
        for ((_, g) in groups.entries
            .sortedByDescending { e ->
                e.value.count { it.takenIn == endedClass } * 100000 + e.value.size
            }.take(MAX_GROUPS)) {
            val first = g.first()
            sb.append(
                "  x${g.size} (taken during $endedClass: ${g.count { it.takenIn == endedClass }}) size=${first.size} " +
                    "threads=${g.map { it.thread }.distinct().take(
                        3,
                    )} classes=${g.map { it.takenIn.substringAfterLast('.') }.distinct().take(4)} " +
                    "oldest=${g.maxOf { now - it.at } / 1_000_000}ms\n",
            )
            frames(first).forEach { sb.append("      at ").append(it).append('\n') }
        }
        return sb.toString()
    }

    private fun frames(r: Rec): List<String> =
        r.where.stackTrace
            .filter { e ->
                !e.className.startsWith("com.ditchoom.buffer.pool.") &&
                    !e.className.contains("PoolTap") &&
                    !e.className.startsWith("kotlinx.coroutines") &&
                    !e.className.startsWith("kotlin.coroutines") &&
                    !e.className.startsWith("com.ditchoom.buffer.BufferFactory")
            }.take(FRAMES)
            .map { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }

    private const val FRAMES = 16
    private const val KEY_FRAMES = 6
    private const val MAX_GROUPS = 10
}
