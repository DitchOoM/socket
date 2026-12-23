package com.ditchoom.io.loop.uring

import platform.posix.EALREADY
import platform.posix.EINVAL
import platform.posix.ENOENT
import platform.posix.EPERM
import platform.posix.ETIME
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The rules of a cancel, with no ring. */
class RingCancelsTests {
    @Test
    fun onlyACancelThatFoundItsOperationRunningIsAskedAgainAndOnlyWhileThatIsHeld() {
        assertEquals(AfterCancel.AskAgain, afterCancel(-EALREADY, targetHeld = true))
        assertEquals(AfterCancel.Over, afterCancel(-EALREADY, targetHeld = false))
        for (result in listOf(0, -ENOENT)) assertEquals(AfterCancel.Over, afterCancel(result, targetHeld = true))
    }

    @Test
    fun theKernelHasLetGoOnlyWhenItSaysSo() {
        for (result in listOf(0, -ENOENT)) assertEquals(KernelHold.LetGo, kernelHoldAfter(result))
        for (result in listOf(-EALREADY, -ETIME, -EINVAL, -EPERM)) assertEquals(KernelHold.NotDone, kernelHoldAfter(result))
    }

    @Test
    fun aCancelAskedAgainWaitsForAQuietTurn() {
        val cancels = RingCancels()
        val cancel = cancelOf(7L, 8L)
        cancels.askAgain(cancel)
        cancels.turnBegins(quiet = false)
        assertEquals(0, cancels.dueCount)
        cancels.turnBegins(quiet = true)
        assertEquals(1, cancels.dueCount)
        assertSame(cancel, cancels.next())
        assertTrue(cancels.isEmpty())
    }

    /** A ring that is never quiet does not keep it waiting for ever. */
    @Test
    fun aCancelAskedAgainOnABusyRingGoesAfterSoManyTurns() {
        val cancels = RingCancels()
        cancels.askAgain(cancelOf(7L, 8L))
        repeat(RingCancels.TURNS_BETWEEN_ASKS - 1) { cancels.turnBegins(quiet = false) }
        assertEquals(0, cancels.dueCount)
        cancels.turnBegins(quiet = false)
        assertEquals(1, cancels.dueCount)
    }
}
