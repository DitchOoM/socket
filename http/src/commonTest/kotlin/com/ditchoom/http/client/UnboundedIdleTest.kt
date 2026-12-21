package com.ditchoom.http.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
class UnboundedIdleTest {
    @Test
    fun aConnectionKeptIdleForEverIsReused() =
        runTest {
            val o =
                Origin(limits = PoolLimits.Default.withIdleFor((PoolIdle.of(Duration.INFINITE) as PoolIdle.Made.Ok).idle), startAt = 1_000)
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            assertEquals("GET /a HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("one"))
            runCurrent()
            assertEquals("one", first.await().value())
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals(1, o.net.dials, "an unbounded idle time retired the connection at once")
            assertEquals("GET /b HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
            assertEquals(1, o.net.dials)
        }
}
