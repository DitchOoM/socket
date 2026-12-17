@file:OptIn(InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Where every run of the process's I/O pool was taken, and by whom, when the buffer library's `IoBufferPool` is the copy
 * `scripts/PoolTapPatch.java` writes: it calls [taken] with each run it hands out and [given] with each run it takes back,
 * so a run that is out at a class's end has the stack and thread of its take. Only with `quiche.poolOut.tap=true`
 * (`-PpoolTapJar`, or the module's own `buildPoolTapJar`, first on `:quic-quiche:jvmTest`'s classpath); the stock library never calls
 * it. It records while the whole run is traced ([enabled]) or while a [TapWindow] is open, and is a no-op otherwise, so a test that
 * wants take sites for its own span pays for the stacks of that span only.
 */
object PoolTap {
    @JvmField val enabled: Boolean = System.getProperty("quiche.poolOut.tap") == "true"

    private val windows = AtomicInteger(0)

    /** Windows open now: while one is, every take is recorded. */
    internal fun open() {
        windows.incrementAndGet()
    }

    internal fun close() {
        windows.decrementAndGet()
    }

    /** Whether the pool in this process tells the tap about its takes: false for the stock jar. Read inside a [TapWindow]. */
    fun installed(): Boolean {
        val probe = BufferPool.io.allocate(PROBE_BYTES.bytes)
        try {
            return out.keys.any { it.run === probe || (it.run as? PlatformBuffer)?.sameMemoryAs(probe) == true }
        } finally {
            probe.freeIfNeeded()
        }
    }

    private fun PlatformBuffer.sameMemoryAs(other: PlatformBuffer): Boolean {
        val a = nativeMemoryAccess?.nativeAddress ?: return false
        return a == other.nativeMemoryAccess?.nativeAddress
    }

    /** One run that is out: where its memory starts, its size class, the thread and the stack that took it, and when. */
    class Take internal constructor(
        val address: Long?,
        val capacity: Int,
        val thread: String,
        val takenIn: String,
        val at: Long,
        val where: Throwable,
        /** The id of the thread that took it: names repeat across the loops of one kind, ids do not. */
        val threadId: Long = -1L,
    )

    /** The runs out now that were taken while the tap recorded, by where their memory starts. */
    fun takes(): Map<Long, Take> {
        val result = HashMap<Long, Take>()
        for (rec in out.values) {
            rec.address?.let {
                result[it] =
                    Take(
                        it,
                        rec.size,
                        rec.thread,
                        rec.takenIn,
                        rec.at,
                        rec.where,
                        rec.threadId,
                    )
            }
        }
        return result
    }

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
        val address: Long?,
        val threadId: Long,
    )

    private val out = ConcurrentHashMap<Key, Rec>()

    /** Called by the patched pool with every run it hands out. */
    @JvmStatic
    fun taken(run: Any?) {
        if (!(enabled || windows.get() > 0) || run == null || run.javaClass.simpleName != "IoRun") return
        val buffer = run as? PlatformBuffer
        out[Key(run)] =
            Rec(
                buffer?.capacity ?: -1,
                Thread.currentThread().name,
                PoolOutEvidence.currentClass,
                System.nanoTime(),
                Throwable(),
                buffer?.nativeMemoryAccess?.nativeAddress?.toLong(),
                @Suppress("DEPRECATION") Thread.currentThread().id,
            )
    }

    /** Called by the patched pool with every run given back. */
    @JvmStatic
    fun given(run: Any?) {
        if (run == null || out.isEmpty()) return
        out.remove(Key(run))
    }

    /** The runs out now, grouped by the stack that took them; the runs taken in [endedClass] first. */
    fun holders(
        endedClass: String,
        maxGroups: Int = MAX_GROUPS,
        classesShown: Int = 4,
    ): String {
        val now = System.nanoTime()
        val recs = out.values.toList()
        val groups = recs.groupBy { r -> frames(r).take(KEY_FRAMES).joinToString("|") + "#" + r.size }
        val sb = StringBuilder("TAP ${recs.size} runs out by take site ($endedClass ended)\n")
        for ((_, g) in groups.entries
            .sortedByDescending { e ->
                e.value.count { it.takenIn == endedClass } * 100000 + e.value.size
            }.take(maxGroups)) {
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

    private const val PROBE_BYTES = 8
    private const val FRAMES = 16
    private const val KEY_FRAMES = 6
    private const val MAX_GROUPS = 10
}
