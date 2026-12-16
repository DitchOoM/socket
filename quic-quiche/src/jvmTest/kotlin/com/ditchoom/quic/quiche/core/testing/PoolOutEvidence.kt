package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.pool.BufferPool

/**
 * What a class that left runs out is reported with, read from the pool's own slabs when it ends: which runs are newly out and
 * where in their slabs they sit (runs taken one after another are neighbours, so one allocation of many shows as a range).
 * Read only for a class that left runs, so a green run pays for the snapshot taken when each class begins and nothing more.
 */
internal object PoolOutEvidence {
    /** The class the listener is in: what [PoolTap] says a run was taken during. */
    @Volatile var currentClass: String = "(before the first class)"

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
                (
                    io.javaClass
                        .getDeclaredField(name)
                        .also { it.isAccessible = true }
                        .get(io) as Array<*>
                ).filterNotNull()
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
}
