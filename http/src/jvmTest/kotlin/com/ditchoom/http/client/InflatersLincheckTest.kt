package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test

/** The spare inflaters, model checked: whoever takes one has it alone until it gives it back, also while the client ends. */
class InflatersModel {
    private val spares = Inflaters(BufferFactory.managed())
    private val taken = ConcurrentHashMap<Inflater, Unit>()

    @Operation
    fun use(): Boolean {
        val mine = spares.take()
        val alone = taken.putIfAbsent(mine, Unit) == null
        taken.remove(mine)
        spares.giveBack(mine)
        return alone
    }

    @Operation
    fun close() = spares.close()
}

/** A run without interleaving: every use is alone. */
class AlwaysAlone {
    fun use(): Boolean = true

    fun close() = Unit
}

class InflatersLincheckTest {
    @Test
    fun anInflaterIsNeverTwoContentsAtOnce() =
        ModelCheckingOptions()
            .iterations(20)
            .invocationsPerIteration(1_000)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(1)
            .actorsAfter(1)
            .sequentialSpecification(AlwaysAlone::class.java)
            .check(InflatersModel::class.java)
}
