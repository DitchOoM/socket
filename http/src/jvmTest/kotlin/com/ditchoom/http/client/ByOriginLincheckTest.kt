package com.ditchoom.http.client

import com.ditchoom.http.Origin
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith

private val ORIGIN = Origin.Https("a.test")

/** Calls that take and leave one origin at once: whoever has it, all have the same one. Every answer is "fine" in every order. */
abstract class OneOriginModel {
    /** Who uses which of the origin's now, a user each time it appears: one record, so that a look at it is one moment. */
    private val users = AtomicReference<List<Any>>(emptyList())

    // Not updateAndGet: its reads and writes are inside the JDK, where the checker never switches threads.
    private fun change(next: (List<Any>) -> List<Any>): List<Any> {
        while (true) {
            val before = users.get()
            val after = next(before)
            if (users.compareAndSet(before, after)) return after
        }
    }

    internal inner class Entry : Held() {
        lateinit var home: ByOrigin<Entry>

        fun used(): String {
            val now = change { it + this }
            change { it - this }.let { }
            return if (now.all { it === this }) "fine" else "two of one origin"
        }

        override fun over() = home.forget(ORIGIN, this)
    }

    internal val origins: ByOrigin<Entry> = ByOrigin { Entry().also { it.home = home() } }

    private fun home(): ByOrigin<Entry> = origins

    fun useIt(): String {
        while (true) {
            val entry = origins.at(ORIGIN)
            if (!entry.hold()) continue
            return entry.used().also { entry.release() }
        }
    }

    /** Control: uses what it found without holding it. */
    fun useUnheld(): String = origins.at(ORIGIN).used()
}

class HeldOriginModel : OneOriginModel() {
    @Operation
    fun use() = useIt()
}

class UnheldOriginModel : OneOriginModel() {
    @Operation
    fun use() = useIt()

    @Operation
    fun useAsFound() = useUnheld()
}

/**
 * Threads switch at the shared words alone. The maps and lists here never change once made, and their thousands of steps would hide the few
 * places that matter: the control was missed until they were left out.
 */
private fun options() =
    ModelCheckingOptions()
        .iterations(10)
        .invocationsPerIteration(5_000)
        .threads(3)
        .actorsPerThread(1)
        .actorsBefore(1)
        .actorsAfter(1)
        .addGuarantee(
            forClasses { name ->
                name.startsWith("kotlin.") ||
                    name == "com.ditchoom.http.Origin\$Https" ||
                    (name.startsWith("java.util.") && !name.startsWith("java.util.concurrent."))
            }.allMethods().treatAsAtomic(),
        )

class ByOriginLincheckTest {
    @Test
    fun twoOfOneOriginAreNeverInUseAtOnce() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(HeldOriginModel::use) }
                    thread {
                        actor(HeldOriginModel::use)
                        actor(HeldOriginModel::use)
                    }
                }
            }.check(HeldOriginModel::class.java)
}

class UnheldOriginLincheckTest {
    @Test
    fun theControlUsesWhatItFoundWithoutHoldingItAndIsCaught() {
        // One found it; the other uses and leaves it, and then makes a new one.
        val scenario =
            options().iterations(0).addCustomScenario {
                parallel {
                    thread { actor(UnheldOriginModel::useAsFound) }
                    thread {
                        actor(UnheldOriginModel::use)
                        actor(UnheldOriginModel::use)
                    }
                }
            }
        assertFailsWith<LincheckAssertionError> { scenario.check(UnheldOriginModel::class.java) }.let { }
    }
}
