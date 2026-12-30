package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.core.edge.RealStreamInboxModel
import com.ditchoom.quic.quiche.core.edge.StreamInboxModel
import org.jetbrains.lincheck.LincheckSettings.MemoryModel
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The orders of a check find Kotlin's large classes rewritten ([rewriteLargeClasses]), whichever check is the first of the process. What Lincheck
 * has rewritten is read from its own store, emptied first.
 */
class LargeClassesLincheckTest {
    @Test
    fun noOrderRewritesALargeClass() {
        assertEquals(emptySet(), rewrittenInAnOrder(MemoryModel.SequentialConsistency))
    }

    @Test
    fun noOrderUnderTheRelaxedModelRewritesALargeClass() {
        assertEquals(emptySet(), rewrittenInAnOrder(MemoryModel.RelaxedJava))
    }

    private fun rewrittenInAnOrder(memory: MemoryModel): Set<String> {
        LincheckBudget.scale // its own rewriting is not to come between
        val store = rewritten()
        store.clear()
        rewriteLargeClasses(memory)
        val before = large(store)
        ModelCheckingOptions()
            .memoryModel(memory)
            .iterations(0)
            .invocationsPerIteration(1)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(StreamInboxModel::bytesCome)
                        actor(StreamInboxModel::theLoopWorks)
                        actor(StreamInboxModel::theConnectionEnds)
                    }
                    thread { actor(StreamInboxModel::theLaneCalls) }
                }
            }.check(RealStreamInboxModel::class.java)
        return large(store) - before
    }

    /** What Lincheck keeps of the classes it rewrote: their bytes by name, for each of its ways to check. */
    @Suppress("UNCHECKED_CAST")
    private fun rewritten(): MutableMap<Any, Map<String, ByteArray>> {
        val service = Class.forName("org.jetbrains.lincheck.jvm.agent.LincheckInstrumentation")
        val store = service.getDeclaredField("transformedClassesCachesByMode").apply { isAccessible = true }
        return store.get(null) as MutableMap<Any, Map<String, ByteArray>>
    }

    private fun large(store: Map<Any, Map<String, ByteArray>>): Set<String> =
        store.values.flatMapTo(mutableSetOf()) { classes -> classes.filterValues { it.size > LARGE }.keys }

    private companion object {
        /** Bytes of a rewritten class. */
        const val LARGE = 400_000
    }
}
