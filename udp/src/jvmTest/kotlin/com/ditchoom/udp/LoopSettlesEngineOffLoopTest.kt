@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    InternalQnetApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetHost
import com.ditchoom.udp.natives.QnetLoadRefusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The first look at a host unpacks and loads a native library, which waits for the disk and for random. No loop's thread does it: the
 * loop that first needs the engine finds it settled.
 */
internal class LoopSettlesEngineOffLoopTest {
    @Test
    fun theFirstLookAtTheHostIsNotOnTheThreadOfTheLoopThatNeedsIt() =
        runTest {
            val lookedOn = CompletableDeferred<String>()
            val engine =
                NativeFirstDatagramEngine({
                    lookedOn.complete(Thread.currentThread().name)
                    QnetEngineLoad.Absent(QnetLoadRefusal.LibraryAbsent(QnetHost.LinuxX64, QnetHost.LinuxX64.resource))
                })
            val loops = SharedLinkLoops(engine, TransportConfig.Default.clocks.monotonic, linkTestFactory)
            try {
                loops.host(NumberedEcho(1))
                val name = lookedOn.await()
                assertNotEquals(Thread.currentThread().name, name, "not the caller's thread")
                assertTrue(!name.endsWith("-0"), "not the loop's thread: $name")
                assertEquals(1, loops.running)
            } finally {
                loops.close(Shutdown.Graceful())
            }
        }
}
