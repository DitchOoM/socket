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
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.EngineFellBack
import com.ditchoom.io.datagram.LinkWaits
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
        return Watch.of(listOf(Observation.Kept(DatagramLayer.Info, recorder)), DrainStart { error("nothing is delivered live") }, clock)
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
                .of(DatagramLayer)
                .map { it.fact }
                .filterIsInstance<EngineFellBack>()
        assertEquals(1, told.size, "the fall-back is told once, not at every open")
        assertEquals(Level.Warning, told[0].level)
        assertTrue(told[0].toString().contains("udp-natives-linux-x64"), "the fact names the artifact to add: ${told[0]}")
    }

    /** Whether libditchoom_qnet is built for the host this JVM runs on: the platform table, not what the engine answers. */
    private fun qnetIsBuiltForThisHost(): Boolean =
        try {
            QnetHost.ofThisJvm()
            true
        } catch (_: QnetLoadRefusal.NoQnetForHost) {
            false
        }

    @Test
    fun aHostWithNativesOpensQnetLinksAndAHostWithoutThemFallsBackToTheJdkSayingSo() {
        val builtHere = qnetIsBuiltForThisHost()
        val engine = NativeFirstDatagramEngine()
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val opened = engine.open(specOf(loopback4(), watch = watched(recorder))) as Opened.Link
        try {
            if (builtHere) assertIs<LinkWaits.Readiness>(opened.link.waits) else assertIs<LinkWaits.Channel>(opened.link.waits)
        } finally {
            opened.link.close()
        }
        val fellBack =
            recorder
                .recording()
                .of(DatagramLayer)
                .map { it.fact }
                .filterIsInstance<EngineFellBack>()
        if (builtHere) {
            assertTrue(fellBack.isEmpty(), "a host with the library does not fall back: $fellBack")
        } else {
            assertEquals(1, fellBack.size, "a host the library is not built for falls back, and says so once")
            assertTrue(fellBack[0].toString().contains("not built for"), "the fact names why: ${fellBack[0]}")
        }
    }

    /** A host's answer is the same each time it is asked: the first open's refusal is not followed by a different failure at the second. */
    @Test
    fun theLoadOfThisHostAnswersTheSameEveryTimeItIsAsked() {
        val builtHere = qnetIsBuiltForThisHost()
        repeat(2) {
            val load = QnetDatagramEngine.ofThisHost()
            if (builtHere) {
                assertIs<QnetEngineLoad.Ready>(load)
            } else {
                assertIs<QnetLoadRefusal.NoQnetForHost>(assertIs<QnetEngineLoad.Absent>(load).why)
            }
        }
    }
}
