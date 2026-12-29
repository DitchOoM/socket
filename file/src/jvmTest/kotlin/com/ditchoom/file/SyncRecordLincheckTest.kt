package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two syncs of one open file fail for two reasons while a save asks how the file stands, over the real [SyncRecord]. In every order the file
 * answers one and the same failure from the first on.
 *
 * [TheLastWordModel] is the control: a record that each failure writes anew. It must fail.
 */
abstract class SyncRecordModel {
    private val heard = AtomicReference<Set<Any>>(emptySet())

    /** A sync fails for the [reason]th reason; what its caller is told. */
    protected abstract fun fail(reason: Int): Any

    /** The failure the file stands at, or [SOUND]. */
    protected abstract fun soFar(): Any

    private fun hears(what: Any) {
        if (what != SOUND) heard.updateAndGet { it + what }
    }

    @Operation(runOnce = true)
    fun aSyncFails() = hears(fail(0))

    @Operation(runOnce = true)
    fun anotherFails() = hears(fail(1))

    @Operation
    fun aSaveAsks() = hears(soFar())

    @Validate
    fun oneFailureIsToldToAll() {
        hears(soFar())
        check(heard.get().size == 1) { "the file told ${heard.get().size} failures" }
    }

    protected companion object {
        const val SOUND = "sound"
    }
}

class RealSyncRecordModel : SyncRecordModel() {
    private val record = SyncRecord()
    private val reasons = listOf(FileFailure.Busy, FileFailure.ReadOnlyVolume)

    override fun fail(reason: Int): Any = record.settle(Durability.Flushed, Outcome.failed(reasons[reason])).fold({ SOUND }, { it })

    override fun soFar(): Any = record.soFar().fold({ SOUND }, { it })
}

class TheLastWordModel : SyncRecordModel() {
    private val stands = AtomicReference<Any>(SOUND)

    override fun fail(reason: Int): Any = reason.also { stands.set(it) }

    override fun soFar(): Any = stands.get()
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(SyncRecordModel::aSyncFails) }
                thread { actor(SyncRecordModel::anotherFails) }
                thread {
                    actor(SyncRecordModel::aSaveAsks)
                    actor(SyncRecordModel::aSaveAsks)
                }
            }
        }

class SyncRecordLincheckTest {
    @Test
    fun aFileStandsAtItsFirstFailedSync() = options().check(RealSyncRecordModel::class.java)
}

class TheLastWordLincheckTest {
    @Test
    fun aRecordThatEachFailureWritesAnewIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(TheLastWordModel::class.java) }
        assertContains(found.stackTraceToString(), "the file told 2 failures")
    }
}
