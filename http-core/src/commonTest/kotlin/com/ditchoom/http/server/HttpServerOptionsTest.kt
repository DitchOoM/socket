package com.ditchoom.http.server

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import com.ditchoom.io.Deadline
import com.ditchoom.sansio.LimitOutOfRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The one set of options every HTTP server takes: its defaults, and that setting one value leaves the others. */
class HttpServerOptionsTest {
    private fun listOfWaits(waits: ServerWaits) = listOf(waits.head, waits.content, waits.write, waits.idle)

    private fun within(time: Duration) = Deadline.Within(time)

    @Test
    fun theDefaults() {
        val options = HttpServerOptions.Default
        assertEquals(listOf(within(30.seconds), within(60.seconds), within(60.seconds), within(2.minutes)), listOfWaits(options.waits))
        assertEquals(64.KiB, options.limits.head.maxHeadBytes)
        assertEquals(256, options.limits.head.maxFields)
        assertEquals(1.MiB, options.limits.unreadBody)
    }

    @Test
    fun aWaitThatIsSetLeavesTheOthers() {
        val setters =
            listOf<(ServerWaits, Deadline) -> ServerWaits>(
                ServerWaits::withHead,
                ServerWaits::withContent,
                ServerWaits::withWrite,
                ServerWaits::withIdle,
            )
        val before = listOfWaits(ServerWaits.Default)
        for ((at, set) in setters.withIndex()) {
            for (wait in listOf(within(7.seconds), Deadline.UntilClosed)) {
                assertEquals(before.mapIndexed { i, old -> if (i == at) wait else old }, listOfWaits(set(ServerWaits.Default, wait)))
            }
        }
    }

    @Test
    fun aWaitOfNoTimeIsRefused() {
        for (wait in listOf(Duration.ZERO, (-1).seconds)) {
            assertFailsWith<IllegalArgumentException> { ServerWaits.Default.withHead(wait) }
            assertFailsWith<IllegalArgumentException> { ServerWaits.Default.withContent(wait) }
            assertFailsWith<IllegalArgumentException> { ServerWaits.Default.withWrite(wait) }
            assertFailsWith<IllegalArgumentException> { ServerWaits.Default.withIdle(wait) }
        }
    }

    @Test
    fun waitsAndLimitsAreSetApart() {
        val waits = ServerWaits.Default.withIdle(5.minutes)
        val head = HeadLimits.Default.withMaxFields(32)
        val limits = ServerLimits.Default.withUnreadBody(64.KiB).withHead(head)
        val options = HttpServerOptions.Default.withWaits(waits).withLimits(limits)
        assertEquals(waits, options.waits)
        assertEquals(head, options.limits.head)
        assertEquals(64.KiB, options.limits.unreadBody)
    }

    /** One smallest and one largest value for every version: less than the smallest would leave no room for a head over HTTP/3. */
    @Test
    fun anUnreadBodyOutsideItsRangeIsRefusedByName() {
        assertEquals(1.KiB, ServerLimits.Default.withUnreadBody(1.KiB).unreadBody)
        assertEquals(Int.MAX_VALUE.bytes, ServerLimits.Default.withUnreadBody(Int.MAX_VALUE.bytes).unreadBody)
        for (bytes in listOf(0.bytes, 1.bytes, 1023.bytes, (Int.MAX_VALUE + 1L).bytes)) {
            val refused = assertFailsWith<LimitOutOfRange> { ServerLimits.Default.withUnreadBody(bytes) }
            assertEquals(HttpLimit.UnreadBodyBytes, refused.which)
            assertEquals(bytes.inWholeBytes, refused.asked)
        }
    }
}
