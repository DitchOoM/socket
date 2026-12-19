package com.ditchoom.sansio.testkit.contract

import com.ditchoom.outcome.FactsOf
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.failureFacts
import com.ditchoom.sansio.testkit.JupiterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The contract every module's failure tree passes. A module subclasses it in its tests and supplies one instance of every
 * leaf of its sealed `XFailure` tree and its one final exception:
 *
 * - every leaf has facts, and the module's exception hands them back through `failureFacts()`;
 * - `Caller` and `Defect` leaves are never retried as they are ([FailureFacts.Retry.NotAsIs]);
 * - `NeverOpened` is used only by the leaves [isOpenPhase] names (a leaf of the open phase can never claim a delivery);
 * - the exception's message is the one the failure derives ([messageOf]), so no leaf needs a free-form message.
 *
 * What a runtime check cannot see, the source rules (`CoreDefaultsCheck`) keep: a leaf is a `data class` or `data object`, and none
 * takes a `String` message in its constructor.
 *
 * Runs under JUnit 4 and JUnit 5 alike, like the sans-io contract suite.
 */
public abstract class FailureTreeContract {
    /** One instance of every leaf of the module's failure tree. */
    protected abstract val leaves: List<FailureFacts>

    /** The leaves that happen in the open phase, before any connection or exchange exists: the only ones that may be `NeverOpened`. */
    protected abstract fun isOpenPhase(leaf: FailureFacts): Boolean

    /** The module's final exception carrying [leaf]. */
    protected abstract fun exceptionOf(leaf: FailureFacts): Throwable

    /** The message the module derives from [leaf]. */
    protected abstract fun messageOf(leaf: FailureFacts): String

    @Test
    @JupiterTest
    public fun theTreeHasLeaves() {
        assertTrue(leaves.isNotEmpty(), "a failure tree with no leaf to check")
    }

    @Test
    @JupiterTest
    public fun everyLeafHasFactsThroughItsException() {
        for (leaf in leaves) {
            val found = exceptionOf(leaf).failureFacts()
            assertEquals(FactsOf.Ours(leaf), found, "$leaf: the exception does not hand its failure back")
        }
    }

    @Test
    @JupiterTest
    public fun callerAndDefectAreNeverRetriedAsTheyAre() {
        for (leaf in leaves) {
            if (leaf.cause == FailureFacts.Cause.Caller || leaf.cause == FailureFacts.Cause.Defect) {
                assertEquals(FailureFacts.Retry.NotAsIs, leaf.retry, "$leaf: a ${leaf.cause} failure must be NotAsIs")
            }
        }
    }

    @Test
    @JupiterTest
    public fun neverOpenedIsOnlyForOpenPhaseLeaves() {
        for (leaf in leaves) {
            if (leaf.state == FailureFacts.State.NeverOpened) {
                assertTrue(isOpenPhase(leaf), "$leaf is NeverOpened but is not an open-phase leaf")
            } else if (isOpenPhase(leaf)) {
                assertIs<FailureFacts.State.NeverOpened>(leaf.state, "$leaf is an open-phase leaf but claims ${leaf.state}")
            }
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
