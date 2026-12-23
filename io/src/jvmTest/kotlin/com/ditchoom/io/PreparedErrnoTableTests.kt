@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** A failure's mapping reads the table and never builds it; the build happens where a socket is opened, and a build that failed for a passing reason is made again there. */
class PreparedErrnoTableTests {
    private val on = OffCaller.vouchedOwnThread()

    private val built = JdkErrnoTable.Built(arrayOf("Zu viele offene Dateien"), intArrayOf(JdkErrnoTable.EMFILE))

    @Test
    fun readingTheTableNeverBuildsIt() {
        var builds = 0
        val table =
            PreparedErrnoTable(room = { true }) {
                builds++
                built
            }
        assertContains(assertIs<JdkErrnoTable.Unavailable>(table.current).reason, "not built before this failure")
        assertEquals(JdkErrnoTable.NO_ERRNO, table.current.errnoOf("Zu viele offene Dateien"))
        assertEquals(0, builds)
    }

    @Test
    fun aPreparedTableIsBuiltOnceAndKept() {
        var builds = 0
        val table =
            PreparedErrnoTable(room = { true }) {
                builds++
                built
            }
        table.prepare(on)
        table.prepare(on)
        assertSame(built, table.current)
        assertEquals(1, builds)
    }

    @Test
    fun aHostThatWillNeverGiveATableIsAskedOnce() {
        var builds = 0
        val never = JdkErrnoTable.Unavailable("the artifact is not on the classpath")
        val table =
            PreparedErrnoTable(room = { true }) {
                builds++
                never
            }
        table.prepare(on)
        table.prepare(on)
        assertSame(never, table.current)
        assertEquals(1, builds)
    }

    @Test
    fun aBuildThatThrewIsReadAsNoTableAndMadeAgainAtTheNextPrepare() {
        val answers =
            mutableListOf<() -> JdkErrnoTable>(
                { throw IOException("Too many open files") },
                { throw InternalError("a file of the JDK's could not be opened") },
                { throw NoClassDefFoundError("Could not initialize class") },
                { built },
            )
        val table = PreparedErrnoTable(room = { true }) { answers.removeAt(0)() }
        table.prepare(on)
        assertContains(assertIs<JdkErrnoTable.Unavailable>(table.current).reason, "Too many open files")
        table.prepare(on)
        assertContains(assertIs<JdkErrnoTable.Unavailable>(table.current).reason, "a file of the JDK's")
        table.prepare(on)
        assertContains(assertIs<JdkErrnoTable.Unavailable>(table.current).reason, "Could not initialize class")
        table.prepare(on)
        assertSame(built, table.current)
        assertEquals(0, answers.size)
    }

    @Test
    fun aBuildBeginsOnlyWithRoomForItAndTheTableStaysUnbuiltUntilThen() {
        var free = false
        var builds = 0
        val table =
            PreparedErrnoTable(room = { free }) {
                builds++
                built
            }
        table.prepare(on)
        table.prepare(on)
        assertEquals(0, builds, "no build began while the process had no room for it")
        assertIs<JdkErrnoTable.Unavailable>(table.current)
        free = true
        table.prepare(on)
        assertSame(built, table.current)
        assertEquals(1, builds)
    }

    @Test
    fun aBuildThatThrewIsNotMadeAgainWithoutRoom() {
        var free = true
        var builds = 0
        val table =
            PreparedErrnoTable(room = { free }) {
                builds++
                throw IOException("No space left on device")
            }
        table.prepare(on)
        free = false
        table.prepare(on)
        assertEquals(1, builds)
        assertContains(assertIs<JdkErrnoTable.Unavailable>(table.current).reason, "No space left on device")
    }
}
