@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.testkit.app

import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.testConfig
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A connection whose close never completes, graceful or not. */
private class NeverCloses : Owned {
    override val at: Where.Link = Where.Link("never-closes")
    override val onThrow: OnThrow = OnThrow.Cut

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport = awaitCancellation()

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport = awaitCancellation()
}

class AppDrainTests {
    @Test
    fun anOwnerThatNeverFinishesEndingIsAnAppDidNotEndAfterTheLimit() =
        runTest {
            val ending = OwnersEnding()
            val app = CoroutineScope(SupervisorJob())
            val owner = ConnectionScope(app, testConfig().endingTold(ending))
            assertNotNull(owner.admit(NeverCloses()))
            app.cancel()
            val failure = assertFailsWith<AppDidNotEnd> { letTheAppEnd(ending, limit = 2.seconds) }
            assertEquals(1, failure.stillEnding)
        }

    @Test
    fun anOwnerThatEndsIsWaitedForAndNothingIsThrown() =
        runTest {
            val ending = OwnersEnding()
            val app = CoroutineScope(SupervisorJob())
            val owner = ConnectionScope(app, testConfig().endingTold(ending))
            app.cancel()
            letTheAppEnd(ending, limit = 2.seconds)
            assertEquals(0, ending.pending)
            assertEquals(Unit, owner.awaitEnd().let { Unit })
        }
}
