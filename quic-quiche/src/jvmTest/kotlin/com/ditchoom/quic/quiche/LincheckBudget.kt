package com.ditchoom.quic.quiche

import org.jetbrains.lincheck.LincheckSettings.MemoryModel
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation

/**
 * Multiplier on every Lincheck budget in this module, read from the `LINCHECK_SCALE` environment
 * variable (default 1: the budgets as written). Scales both the scenario count and the invocations
 * per scenario, so total work grows with the square of the value.
 */
internal object LincheckBudget {
    val scale: Int = System.getenv("LINCHECK_SCALE")?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    init {
        println("[lincheck] LINCHECK_SCALE=$scale")
        rewriteLargeClasses(MemoryModel.SequentialConsistency)
    }

    fun scaled(base: Int): Int = base * scale
}

/**
 * Has Lincheck rewrite Kotlin's two largest classes of collection functions, before any check runs an order.
 *
 * Lincheck 4.0 gives one order 30 s of the clock, and rewrites a class for its checks the first time an order uses it, inside those 30 s; the
 * rewritten class then serves every later check of the process. Any use of Kotlin's `ArrayDeque` brings in the functions on arrays, thousands of
 * methods in one class: rewriting that one took 15 and 22 s of the first order on two CI runners, and a check that was the first of
 * its process was said to hang. The classes of what a model's fields hold are rewritten as the model is made, which no clock runs for, so
 * this model holds an object of each. The two memory models keep a rewritten class each.
 */
internal fun rewriteLargeClasses(memory: MemoryModel) =
    ModelCheckingOptions()
        .memoryModel(memory)
        .iterations(0)
        .invocationsPerIteration(1)
        .addCustomScenario { parallel { thread { actor(HoldsLargeClassesModel::nothing) } } }
        .check(HoldsLargeClassesModel::class.java)

/** Its fields are objects of classes inside `ArraysKt` and `CollectionsKt`: Lincheck rewrites the class around an object's class with it. */
class HoldsLargeClassesModel {
    @Suppress("unused")
    private val inArrays = arrayOf(0).asIterable()

    @Suppress("unused")
    private val inCollections = listOf(0).asSequence()

    @Operation
    fun nothing() = Unit
}
