package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.transport.TransportConfig
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Names the holder of every pool run still out when a test class ends: the stack that took it, the thread, how many references
 * it still has (a slice that was never freed keeps its run), and whether the class that took it is the one that ended.
 *
 * Switched on by `quiche.poolOut.trace=true` (`-PpoolOutTrace`); off, [factory] and [transport] answer what they were given and
 * nothing is recorded. On, a connection built on [transport] takes its memory from a [TracingBufferFactory], which hands out the
 * pool's own buffer and records, for each, the [Throwable] that took it. Which runs are still out is read from the buffer's own
 * reference word when the class ends; nothing is recorded on release, so the instrument adds one stack capture to a take and
 * nothing to a give.
 *
 * Runs the library takes from the process pool without this factory (the warm-up's shared loops, a fixture that names
 * `BufferPool.io`) are not recorded: the report says how many of the runs out that leaves untraced.
 */
internal object PoolOutTrace {
    val enabled: Boolean = System.getProperty("quiche.poolOut.trace") == "true"

    /** The class the listener is in: what a run's record says it was taken during. */
    @Volatile var currentClass: String = "(before the first class)"

    private val taken = ConcurrentLinkedQueue<Taken>()
    private val sincePrune = AtomicLong()

    /** [inner] itself, or when the trace is on, [inner] under a recording decorator. */
    fun factory(inner: BufferFactory): BufferFactory = if (enabled) TracingBufferFactory(inner) else inner

    /** The default transport, its memory traced when the trace is on. */
    fun transport(): TransportConfig =
        if (enabled) TransportConfig.Default.withBufferFactory(TracingBufferFactory(BufferPool.io)) else TransportConfig.Default

    internal fun record(
        buffer: PlatformBuffer,
        size: Long,
    ) {
        if (stateOf(buffer) == null) return
        taken.add(Taken(buffer, size, Thread.currentThread().name, currentClass, System.nanoTime(), Throwable()))
        if (sincePrune.incrementAndGet() % PRUNE_EVERY == 0L) taken.removeIf { !it.isOut() }
    }

    /** The runs taken through a traced factory that are still out, grouped by where they were taken; a few lines, a stack per group. */
    fun holders(endedClass: String, outNow: Int): String {
        val out = taken.filter { it.isOut() }
        if (out.isEmpty()) return "HOLDERS none traced of $outNow out (the rest are taken outside a traced factory)"
        val groups = out.groupBy { it.key() }.entries.sortedByDescending { it.value.size }
        val sb = StringBuilder("HOLDERS ${out.size} traced of $outNow out; ${outNow - out.size} untraced; $endedClass ended\n")
        for ((_, group) in groups.take(MAX_GROUPS)) {
            val first = group.first()
            val mine = group.count { it.takenIn == endedClass }
            val now = System.nanoTime()
            sb.append(
                "  x${group.size} (during $endedClass: $mine) size=${group.map { it.size }.distinct()} refs=${group.map { it.refs() }.distinct()} " +
                    "threads=${group.map { it.thread }.distinct().take(4)} classes=${group.map { it.takenIn.substringAfterLast('.') }.distinct().take(4)} " +
                    "oldest=${group.maxOf { now - it.at } / 1_000_000}ms\n",
            )
            first.frames().forEach { sb.append("      at ").append(it).append('\n') }
        }
        return sb.toString()
    }

    /**
     * The runs of the process pool that are out right now, each as `class:slab.k`, read from the pool's slabs (a run's `out`
     * flag is kept while assertions are on, as they are in tests). Runs taken one after another in one fresh slab are
     * neighbours, so a list a component took at once shows as a range.
     */
    fun outRuns(): Set<String> {
        val result = HashSet<String>()
        val io = BufferPool.io
        fun pools(): List<Pair<String, Any>> {
            fun array(name: String): List<Any> =
                (io.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(io) as Array<*>).filterNotNull()
            return listOf("run" to (io as Any)) +
                array("smalls").mapIndexed { i, p -> "small$i" to p } + array("larges").mapIndexed { i, p -> "large$i" to p }
        }
        for ((name, pool) in pools()) {
            val table = field(pool, "table").let { atomicValue(it) } as? Array<*> ?: continue
            for (slab in table) {
                if (slab == null) continue
                val runs = field(slab, "runs") as? Array<*> ?: continue
                for (run in runs) {
                    if (run == null) continue
                    val out = atomicValue(field(run, "out")) as? Int ?: continue
                    if (out == 1) result.add("$name:${field(slab, "index")}.${field(run, "k")}")
                }
            }
        }
        return result
    }

    /** The runs out now that were not in [before], by pool class, as slab ranges. */
    fun describeNew(before: Set<String>): String {
        val fresh = outRuns() - before
        if (fresh.isEmpty()) return "none (or run flags are off)"
        return fresh
            .groupBy { it.substringBefore(':') }
            .entries
            .joinToString("; ") { (cls, ids) ->
                val bySlab = ids.map { it.substringAfter(':') }.groupBy { it.substringBefore('.') }
                "$cls x${ids.size} in slabs " + bySlab.entries.joinToString(",") { (slab, ks) -> "$slab(${ks.size})" }
            }
    }

    private fun field(
        target: Any,
        name: String,
    ): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                return c.getDeclaredField(name).also { it.isAccessible = true }.get(target)
            } catch (e: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    /** What a Kotlin atomic holds: `AtomicReference`, `AtomicInt` and `AtomicArray` wrap the JDK's. */
    private fun atomicValue(atomic: Any?): Any? =
        when (atomic) {
            null -> null
            is java.util.concurrent.atomic.AtomicReference<*> -> atomic.get()
            is java.util.concurrent.atomic.AtomicInteger -> atomic.get()
            is java.util.concurrent.atomic.AtomicReferenceArray<*> -> Array(atomic.length()) { atomic.get(it) }
            else -> field(atomic, "value") ?: field(atomic, "array") ?: field(atomic, "ref")
        }.let { if (it is java.util.concurrent.atomic.AtomicReference<*>) it.get() else it }

    private fun stateOf(buffer: PlatformBuffer): java.lang.reflect.Field? {
        var c: Class<*>? = buffer.javaClass
        while (c != null) {
            if (c.simpleName == "PooledState") return c.getDeclaredField("word").also { it.isAccessible = true }
            c = c.superclass
        }
        return null
    }

    private class Taken(
        val buffer: PlatformBuffer,
        val size: Long,
        val thread: String,
        val takenIn: String,
        val at: Long,
        val where: Throwable,
    ) {
        private val field = stateOf(buffer)!!

        fun refs(): Int = (field.getInt(buffer) and REFS_MASK)

        fun isOut(): Boolean = refs() != 0

        /** The library frames that took it, past the instrument's own and the coroutine machinery's. */
        fun frames(): List<String> =
            where.stackTrace
                .filter { "PoolOutTrace" !in it.className && "TracingBufferFactory" !in it.className }
                .filter { !it.className.startsWith("kotlinx.coroutines") && !it.className.startsWith("kotlin.coroutines") }
                .take(FRAMES)
                .map { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }

        fun key(): String = frames().take(KEY_FRAMES).joinToString("|") + "#" + size
    }

    internal class TracingBufferFactory(
        private val delegate: BufferFactory,
    ) : BufferFactory {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.allocate(size, byteOrder).also { record(it, size.inWholeBytes) }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.wrap(array, byteOrder)

        override fun decorate(buffer: PlatformBuffer): PlatformBuffer = delegate.decorate(buffer)

        override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory
    }

    /** `PooledState`'s reference count: the low 30 bits of its word. */
    private const val REFS_MASK = (1 shl 30) - 1
    private const val PRUNE_EVERY = 4096L
    private const val MAX_GROUPS = 8
    private const val FRAMES = 14
    private const val KEY_FRAMES = 5
}
