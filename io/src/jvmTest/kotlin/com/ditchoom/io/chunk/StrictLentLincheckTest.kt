package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReleasedWhileInUse
import com.ditchoom.buffer.StrictBorrows
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentAfterScope
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * Model checks a read of lent bytes ([LeaseTable.use], as every `Lent` read goes) racing the lending's end on another
 * thread. The property: no byte is read after the end went through. Without strict mode the model checker finds the
 * interleaving where the read passes the lease check, the end lands, and the read goes on (the lease number's miss by
 * design). In strict mode it finds none: the end either comes first (the read is refused with [LentAfterScope]) or sees the
 * pin (and is refused with [ReleasedWhileInUse]).
 */
@OptIn(InternalIoApi::class, InternalBufferApi::class)
abstract class LentReadRacingEnd(
    strict: Boolean,
) {
    init {
        StrictBorrows.enabled = strict
    }

    private val table = LeaseTable(firstSlots = 2)
    private val ended = AtomicBoolean(false)
    private val readAfterEnd = AtomicBoolean(false)
    private val lease: Long =
        run {
            val buffer = BufferFactory.managed().allocate(2.bytes)
            buffer.writeByte(1)
            buffer.writeByte(2)
            buffer.resetForRead()
            table.lend(buffer, table.stripe())
        }

    @Operation
    fun read() {
        try {
            table.use(lease) { bytes ->
                while (bytes.hasRemaining()) {
                    bytes.readByte()
                    if (ended.get()) readAfterEnd.set(true)
                }
            }
        } catch (over: LentAfterScope) {
            // Ended first: refused, nothing read.
        }
    }

    @Operation
    fun end() {
        try {
            table.end(lease)
            ended.set(true)
        } catch (refused: ReleasedWhileInUse) {
            // Strict mode: the read was under way, the lending stays out.
        }
    }

    @Validate
    fun noByteWasReadAfterTheEnd() {
        check(!readAfterEnd.get()) { "a read took lent bytes after their lending ended" }
    }

    protected fun options() =
        ModelCheckingOptions()
            .threads(2)
            .iterations(1)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                parallel {
                    thread { actor(LentReadRacingEnd::read) }
                    thread { actor(LentReadRacingEnd::end) }
                }
            }

    @AfterTest
    fun strictOff() {
        StrictBorrows.enabled = false
        StrictBorrows.takeFailures()
    }
}

class LeaseCheckMissesARacingEndLincheckTest : LentReadRacingEnd(strict = false) {
    @Test
    fun theModelCheckerFindsAReadAfterTheEnd() {
        val found = assertFails { options().check(this::class) }
        // The validation's own failure, not any other: the interleaving where the read went on after the end.
        assertTrue("a read took lent bytes after their lending ended" in found.message.orEmpty(), found.message)
    }
}

class StrictPinCatchesARacingEndLincheckTest : LentReadRacingEnd(strict = true) {
    @Test
    fun noInterleavingReadsAfterTheEnd() {
        options().check(this::class)
    }
}
