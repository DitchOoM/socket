@file:OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LimitExceeded
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A link that holds less in one piece ([mostBytes][com.ditchoom.io.InPlaceReads]) than its reader may leave unread is never asked for more
 * than that: it could only answer with less.
 */
class InPlaceReadBoundTests {
    private fun ScriptedInPlace.asInput(): ByteIn =
        object : ByteIn {
            override val readPolicy = Deadline.UntilClosed
            override val scopedReads = this@asInput
        }

    private suspend fun ScriptedInPlace.refusal(
        atLeast: Int = 1,
        block: Lent.() -> Unit = { },
    ): Failure = withTimeout(5.seconds) { asInput().read(atLeast = atLeast, block = block).fold({ fail("read") }, { it }) }

    @Test
    fun aReadForMoreThanTheLinkHoldsInOnePieceIsRefusedAndTheNextOneReads() =
        runTest {
            val link = ScriptedInPlace(mostBytes = 16.bytes)
            link.arrive("0123456789abcdef0123")
            assertIs<LimitExceeded>(link.refusal(atLeast = 17))
            assertEquals(20, link.asInput().read { remaining.also { skip() } }.fold({ it }, { fail("$it") }))
        }

    @Test
    fun aReadAfterABlockThatLeftAllTheLinkCanHoldIsRefused() =
        runTest {
            val link = ScriptedInPlace(mostBytes = 16.bytes)
            link.arrive("0123456789abcdef")
            link.asInput().read { }.fold({ }, { fail("$it") })
            assertIs<LimitExceeded>(link.refusal())
        }
}
