package com.ditchoom.udp

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [SharedCounts] model checked: links on several threads ask for different rooms at once. [Validate] checks the promise: everyone gets the
 * room asked for, and the largest table stays, so a link that comes later makes none.
 *
 * [LastOneStays] is the control: a table stored without a look at what another thread stored meanwhile. It MUST fail; if it passes, this
 * check no longer reaches two askers at once.
 */
abstract class SharedCountsModel {
    protected class Table(
        override val room: Int,
    ) : CountTable

    protected interface Shared {
        val latest: Table

        fun atLeast(count: Int): Table
    }

    protected abstract val shared: Shared

    @Volatile
    private var tooSmall = false

    @Volatile
    private var askedForMost = false

    private fun ask(count: Int) {
        if (shared.atLeast(count).room < count) tooSmall = true
    }

    @Operation
    fun few() = ask(FEW)

    @Operation
    fun most() {
        ask(MOST)
        askedForMost = true
    }

    @Validate
    fun everyoneHadRoomAndTheLargestStays() {
        check(!tooSmall) { "a link got a table smaller than its room" }
        if (askedForMost) check(shared.latest.room == MOST) { "the largest table was lost: ${shared.latest.room}" }
    }

    private companion object {
        const val FEW = 4
        const val MOST = 8
    }
}

class SharedCountsAsBuilt : SharedCountsModel() {
    override val shared =
        object : Shared {
            private val real = SharedCounts(::Table)
            override val latest get() = real.latest

            override fun atLeast(count: Int) = real.atLeast(count)
        }
}

class LastOneStays : SharedCountsModel() {
    override val shared =
        object : Shared {
            @Volatile
            override var latest = Table(0)
                private set

            override fun atLeast(count: Int): Table {
                val seen = latest
                if (seen.room >= count) return seen
                return Table(count).also { latest = it }
            }
        }
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(SharedCountsModel::most) }
                thread {
                    actor(SharedCountsModel::few)
                    actor(SharedCountsModel::few)
                }
                thread { actor(SharedCountsModel::most) }
            }
        }

class SharedCountsLincheckTest {
    @Test
    fun everyoneGetsTheRoomAskedForAndTheLargestStays() {
        options().check(SharedCountsAsBuilt::class.java)
    }

    @Test
    fun aTableStoredWithoutALookLosesTheLargest() {
        val lost = assertFailsWith<LincheckAssertionError> { options().check(LastOneStays::class.java) }
        assertContains(lost.message.orEmpty(), "the largest table was lost")
    }
}
