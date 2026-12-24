@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * A cell that pieces share, model checked: two threads take pieces and give them back while its owner lets go. No two pieces overlap, no
 * piece is handed out of a cell that went back, the cell goes back once, and what is counted at the end is nothing.
 */
internal open class SharedCellModel {
    private val counted = AtomicLong(KeptPieces.SHARED.toLong())
    private val freed = AtomicInteger()
    private val under = BufferFactory.managed().allocate(KeptPieces.SHARED.bytes)
    private val memory =
        object : PlatformBuffer by under {
            override fun freeNativeMemory() {
                freed.incrementAndGet()
            }
        }
    private val budget =
        object : PieceBudget {
            override fun charge(bytes: Long): Boolean = true

            override fun refund(bytes: Long) {
                counted.addAndGet(-bytes)
            }
        }
    protected val cell = SharedCell(memory, budget)
    private val taken = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    private val owned = AtomicInteger(1)

    protected open fun take(): Int = cell.take(PIECE)

    @Operation
    fun aPieceIsMadeAndGivenBack() {
        val at = take()
        if (at < 0) return
        check(freed.get() == 0) { "a piece of a cell that went back" }
        taken.add(at)
        cell.returned(PIECE)
    }

    @Operation
    fun theOwnerLetsGo() {
        if (owned.getAndSet(0) == 1) cell.letGo()
    }

    @Validate
    fun everythingWentBackOnce() {
        theOwnerLetsGo()
        check(taken.toSet().size == taken.size) { "two pieces lie on each other: $taken" }
        check(freed.get() == 1) { "given back ${freed.get()} times" }
        check(counted.get() == 0L) { "still counted: ${counted.get()}" }
    }

    protected companion object {
        const val PIECE = 512
    }
}

/** The control: a piece is taken without holding the cell first. The check must see a piece of a cell that went back. */
internal class UnheldPieceControl : SharedCellModel() {
    override fun take(): Int {
        val at = cell.take(PIECE)
        if (at < 0) return at
        // Held a step late: the piece lets go and holds again.
        cell.letGo()
        return if (cell.take(0) >= 0) at else at
    }
}

class KeptPiecesLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(30)
            .invocationsPerIteration(2_000)

    @Test
    fun aSharedCellGoesBackOnceAndItsPiecesNeverOverlap() {
        options().check(SharedCellModel::class.java)
    }

    @Test
    fun theModelSeesAPieceOfACellThatWentBack() {
        assertFails { options().check(UnheldPieceControl::class.java) }.let { }
    }
}
