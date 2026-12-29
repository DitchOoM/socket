@file:OptIn(InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Bytes an app kept are closed from two threads, over the real [KeptBytes]. In every order each piece's memory goes back once.
 *
 * [ClosesWhatItSawModel] is the control: a close that looks whether another came first. It must fail.
 */
abstract class KeptBytesModel {
    protected val freed = AtomicInteger()

    protected abstract fun release()

    @Operation
    fun itIsClosed() = release()

    @Validate
    fun eachPieceIsBackOnce() = check(freed.get() == PIECES) { "$PIECES pieces, ${freed.get()} went back" }

    protected companion object {
        const val PIECES = 2
    }
}

class RealKeptBytesModel : KeptBytesModel() {
    private inner class Counted(
        private val under: PlatformBuffer = BufferFactory.managed().allocate(1.bytes),
    ) : PlatformBuffer by under {
        override fun freeNativeMemory() {
            freed.incrementAndGet()
        }
    }

    private val kept = KeptBytes(List(PIECES) { byteSegmentsOfChunk(Counted()) })

    override fun release() = kept.close()
}

class ClosesWhatItSawModel : KeptBytesModel() {
    private val open = AtomicInteger(1)

    override fun release() {
        if (open.get() == 0) return
        open.set(0)
        freed.addAndGet(PIECES)
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(KeptBytesModel::itIsClosed) }
                thread {
                    actor(KeptBytesModel::itIsClosed)
                    actor(KeptBytesModel::itIsClosed)
                }
            }
        }

class KeptBytesLincheckTest {
    @Test
    fun keptBytesGoBackOnceHoweverOftenTheyAreClosed() = options().check(RealKeptBytesModel::class.java)
}

class ClosesWhatItSawLincheckTest {
    @Test
    fun aCloseThatLooksFirstIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ClosesWhatItSawModel::class.java) }
        assertContains(found.stackTraceToString(), "went back")
    }
}
