package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.core.edge.OwnedFactory
import com.ditchoom.quic.quiche.core.edge.PoolOwners
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.GlobalScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An unnamed run is never silent: a run taken outside every factory while a [TapWindow] is open is listed with its size class, its
 * place, its thread and its time, and told as the test's own or as foreign.
 */
class TapWindowTests {
    @Test
    fun aRunTakenOutsideAnyFactoryInTheWindowIsNamedWithItsPlaceAndIsTheTestsOwn() {
        TapWindow.open("own-run", TapWindowTests::class.java).use { window ->
            assertTrue(PoolTap.installed(), "the module's jvmTest runs the pool the tap patches (buildPoolTapJar)")
            val planted = BufferPool.io.allocate(100.bytes)
            try {
                val (seen, _) = window.unnamed(PoolOwners.snapshot())
                val mine = seen.single { it.thread == Thread.currentThread().name }
                assertTrue(
                    mine.site.contains("TapWindowTests.aRunTakenOutsideAnyFactoryInTheWindowIsNamedWithItsPlaceAndIsTheTestsOwn"),
                    "its place is this test: ${mine.text()}",
                )
                assertTrue(mine.origin is TakerOrigin.ThisTest, "the taker is the window's test: ${mine.text()}")
                assertFalse(mine.origin.foreign)
                assertTrue(mine.capacity >= 100, "its size class: ${mine.text()}")
                assertTrue(mine.msSinceOpen!! >= 0)
            } finally {
                planted.freeIfNeeded()
            }
        }
    }

    @Test
    fun aRunTakenByACoroutineOfAnotherTestIsToldForeignWithThatTestsName() {
        TapWindow.open("foreign-run", TapWindowTests::class.java).use { window ->
            val other = AnotherTestsStillRunning()
            recordedBlocking { other.leakOneIn(GlobalScope).join() }
            try {
                val (seen, _) = window.unnamed(PoolOwners.snapshot())
                val foreign = seen.single { it.origin.foreign }
                val origin = foreign.origin as TakerOrigin.OtherTest
                assertEquals(AnotherTestsStillRunning::class.java.name, origin.testClass, foreign.text())
                assertTrue(foreign.site.contains("AnotherTestsStillRunning"), "its place: ${foreign.text()}")
                assertTrue(window.record("listing", PoolOwners.snapshot()).contains("FOREIGN, another test's code"))
            } finally {
                other.held.forEach { (it as com.ditchoom.buffer.PlatformBuffer).freeIfNeeded() }
            }
        }
    }

    @Test
    fun aRunTakenBeforeTheWindowIsCountedAndNotListedAndANamedRunIsNotUnnamed() {
        val early = BufferPool.io.allocate(100.bytes)
        val factory = OwnedFactory.of("tapwindow")
        try {
            TapWindow.open("early", TapWindowTests::class.java).use { window ->
                val named = factory.allocate(100.bytes)
                try {
                    val (seen, before) = window.unnamed(PoolOwners.snapshot())
                    assertTrue(before.values.sum() >= 1, "the run taken before the window is counted by class: $before")
                    assertTrue(
                        seen.none { it.thread == Thread.currentThread().name },
                        "a run a factory took is named by it, not listed as unnamed: ${seen.map { it.text() }}",
                    )
                } finally {
                    named.freeIfNeeded()
                }
            }
        } finally {
            early.freeIfNeeded()
        }
    }

    @Test
    fun aLibraryThreadIsOfThisTestOnlyWhenItTookMemoryForThisTestsConnections() {
        TapWindow.open("threads", TapWindowTests::class.java).use { window ->
            val loop = listOf(StackTraceElement("com.ditchoom.quic.quiche.core.loop.ClientLoop", "run", "ClientLoop.kt", 10))
            val served = window.originOf(loop, "quic-loop-1", setOf("quic-loop-1"))
            val other = window.originOf(loop, "quic-loop-2", setOf("quic-loop-1"))
            assertTrue(served is TakerOrigin.LoopOfThisTest && !served.foreign, served.label)
            assertTrue(other is TakerOrigin.ThreadOfNoConnectionOfThisTest && other.foreign, other.label)
        }
    }

    @Test
    fun aLibraryThreadAliveBeforeTheWindowOpenedIsToldAsAnEarlierTestsLoop() {
        TapWindow.open("earlier-loop", TapWindowTests::class.java).use { window ->
            val loop = listOf(StackTraceElement("com.ditchoom.quic.quiche.core.loop.ServerLoop", "run", "ServerLoop.kt", 10))
            val earlier = window.originOf(loop, "quic-core-server", emptySet(), alreadyRunning = true)
            val during = window.originOf(loop, "quic-core-server", emptySet(), alreadyRunning = false)
            assertTrue(earlier.foreign && earlier.label.contains("alive before this test began"), earlier.label)
            assertTrue(during.foreign && during.label.contains("started during this test"), during.label)
        }
    }

    @Test
    fun aCoroutinesNameOnTheThreadDoesNotMakeALoopOfThisTestForeign() {
        TapWindow.open("coroutine-suffix", TapWindowTests::class.java).use { window ->
            val loop = listOf(StackTraceElement("com.ditchoom.quic.quiche.core.loop.ServerLoop", "run", "ServerLoop.kt", 10))
            val served = window.originOf(loop, "quic-core-server", setOf("quic-core-server @coroutine#12"))
            assertTrue(served is TakerOrigin.LoopOfThisTest && !served.foreign, served.label)
        }
    }
}
