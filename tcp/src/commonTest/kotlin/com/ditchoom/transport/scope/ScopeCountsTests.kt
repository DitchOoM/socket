@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What an owner says its endpoints hold open: the sum of theirs, awaited as a flow, with an ended endpoint counted until it is back at zero. */
class ScopeCountsTests {
    private class Endpoint(
        links: Int,
        conns: Int,
    ) : Tallied {
        val links = MutableStateFlow(links)
        val conns = MutableStateFlow(conns)
        override val openLinks: StateFlow<Int> get() = links
        override val liveConns: StateFlow<Int> get() = conns
    }

    @Test
    fun anOwnerWithNoEndpointsHoldsNothing() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()))
            assertEquals(0, owner.facts.openLinks.first())
            assertEquals(0, owner.facts.liveConns.first())
        }

    @Test
    fun theSumsAreOfTheEndpointsTheOwnerHoldsAndFollowEachOfThem() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()))
            val a = Endpoint(links = 1, conns = 2)
            val b = Endpoint(links = 3, conns = 0)
            owner.facts.attach(a)
            owner.facts.attach(b)
            assertEquals(4, owner.facts.openLinks.first())
            assertEquals(2, owner.facts.liveConns.first())
            a.links.value = 0
            b.links.value = 0
            owner.facts.openLinks.first { it == 0 }
        }

    @Test
    fun anEndedEndpointIsCountedUntilItsSocketsAreClosedAndThenDropped() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()))
            val ended = Endpoint(links = 1, conns = 1)
            owner.facts.attach(ended).dispose()
            assertEquals(1, owner.facts.openLinks.first(), "its socket closes after it ended: still counted")
            ended.links.value = 0
            ended.conns.value = 0
            owner.facts.attach(Endpoint(links = 5, conns = 0))
            assertEquals(5, owner.facts.openLinks.first(), "the next attach dropped what had returned to zero")
        }
}
