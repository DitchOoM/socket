@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    InternalQnetApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.EngineFellBack
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.Udp
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetHost
import com.ditchoom.udp.natives.QnetLoadRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The engine a JVM opens its links with: qnet's where the host has it, else the JDK's, saying so once. */
internal class NativeFirstEngineTests {
    private val absent =
        QnetEngineLoad.Absent(QnetLoadRefusal.LibraryAbsent(QnetHost.LinuxX64, QnetHost.LinuxX64.resource))

    private fun watched(recorder: Recorder<*>): Watch {
        val clock =
            object : Clock {
                override fun now(): Nanos = Nanos(1L)

                override suspend fun sleepUntil(time: Nanos) = Unit
            }
        return Watch.of(listOf(Observation.Kept(Udp.Info, recorder)), DrainStart { error("nothing is delivered live") }, clock)
    }

    @Test
    fun aHostWithNoNativesOpensTheJdkEngineAndTellsOnceWhatToAdd() {
        val engine = NativeFirstDatagramEngine(absent)
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val watch = watched(recorder)
        val first = engine.open(specOf(loopback4(), watch = watch)) as Opened.Link
        val second = engine.open(specOf(loopback4(), watch = watch)) as Opened.Link
        try {
            assertIs<LinkWaits.Channel>(first.link.waits)
            assertIs<LinkWaits.Channel>(second.link.waits)
        } finally {
            first.link.close()
            second.link.close()
        }
        val told =
            recorder
                .recording()
                .of(Udp)
                .map { it.fact }
                .filterIsInstance<EngineFellBack>()
        assertEquals(1, told.size, "the fall-back is told once, not at every open")
        assertEquals(Level.Warning, told[0].level)
        assertTrue(told[0].toString().contains("udp-natives-linux-x64"), "the fact names the artifact to add: ${told[0]}")
    }

    @Test
    fun aHostWithNativesOpensQnetLinksAndTellsNothingOfFalling() {
        val engine = NativeFirstDatagramEngine()
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val opened = engine.open(specOf(loopback4(), watch = watched(recorder))) as Opened.Link
        try {
            assertIs<LinkWaits.Readiness>(opened.link.waits)
        } finally {
            opened.link.close()
        }
        assertTrue(
            recorder
                .recording()
                .of(Udp)
                .map { it.fact }
                .none { it is EngineFellBack },
        )
    }
}
