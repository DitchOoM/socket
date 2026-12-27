package com.ditchoom.sansio.testkit.contract

import com.ditchoom.outcome.FactsOf
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.failureFacts
import com.ditchoom.sansio.testkit.JupiterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The contract every module's failure tree passes. A module subclasses it in its tests and supplies one instance of every
 * leaf of its sealed `XFailure` tree and its one final exception:
 *
 * - the module's exception hands every leaf back through `failureFacts()`, so its kind is asked of the exception as well;
 * - the exception's message is the one the failure derives ([messageOf]), so no leaf needs a free-form message.
 *
 * What a runtime check cannot see, the source rules (`CoreDefaultsCheck`) keep: a leaf is a `data class` or `data object`, and none
 * takes a `String` message in its constructor.
 *
 * Runs under JUnit 4 and JUnit 5 alike, like the sans-io contract suite.
 */
public abstract class FailureTreeContract {
    /** One instance of every leaf of the module's failure tree. */
    protected abstract val leaves: List<Failure>

    /** The module's final exception carrying [leaf]. */
    protected abstract fun exceptionOf(leaf: Failure): Throwable

    /** The message the module derives from [leaf]. */
    protected abstract fun messageOf(leaf: Failure): String

    @Test
    @JupiterTest
    public fun theTreeHasLeaves() {
        assertTrue(leaves.isNotEmpty(), "a failure tree with no leaf to check")
    }

    @Test
    @JupiterTest
    public fun everyLeafComesBackFromItsException() {
        for (leaf in leaves) {
            val found = exceptionOf(leaf).failureFacts()
            assertEquals(FactsOf.Ours(leaf), found, "$leaf: the exception does not hand its failure back")
        }
    }

    @Test
    @JupiterTest
    public fun theMessageComesFromTheFailure() {
        for (leaf in leaves) {
            assertEquals(messageOf(leaf), exceptionOf(leaf).message, "$leaf: the exception's message is not the failure's")
        }
    }
}
