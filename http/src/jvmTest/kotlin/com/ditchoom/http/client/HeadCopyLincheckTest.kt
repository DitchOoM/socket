@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadOctets
import com.ditchoom.http.NamedFields
import com.ditchoom.sansio.FieldName
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test

/** Two copies of a head's octets, and the call that leaves them: none reads them after they went back, and they go back once. */
internal class HeadCopyModel {
    private val memory = WatchedMemory()
    private val octets = HeadKept.Octets(HeadOctets(memory))
    private val done = AtomicInt(0)

    init {
        octets.keep(OneField)
    }

    private object OneField : NamedFields {
        override val size: Int get() = 1

        override fun name(index: Int) = FieldName("a")

        override fun value(index: Int): ReadBuffer = BufferFactory.managed().allocate(1.bytes)

        override fun nameIs(
            index: Int,
            name: FieldName,
        ): Boolean = name.text == "a"
    }

    private fun copy() {
        try {
            check(octets.copied().size == 1)
        } catch (_: ResponseAfterBlock) {
        }
        done.addAndFetch(1).let { }
    }

    @Operation(runOnce = true)
    fun oneCopies() = copy()

    @Operation(runOnce = true)
    fun anotherCopies() = copy()

    @Operation(runOnce = true)
    fun callLeaves() {
        octets.leave()
        done.addAndFetch(1).let { }
    }

    @Validate
    fun givenBackOnceAndReadBefore() {
        check(memory.readsAfterFree.load() == 0) { "an octet was read after it was given back" }
        val frees = memory.made.sumOf { it.frees.load() }
        check(frees <= 1) { "given back $frees times" }
        if (done.load() == 3) check(frees == 1) { "never given back" }
    }
}

class HeadCopyLincheckTest {
    @Test
    fun aCopyAndTheCallThatLeavesNeverShareFreedOctets() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                parallel {
                    thread { actor(HeadCopyModel::oneCopies) }
                    thread { actor(HeadCopyModel::anotherCopies) }
                    thread { actor(HeadCopyModel::callLeaves) }
                }
            }.check(HeadCopyModel::class.java)
}
