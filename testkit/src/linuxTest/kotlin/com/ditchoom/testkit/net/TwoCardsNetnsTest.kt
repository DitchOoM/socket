@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.testkit.net

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.pclose
import platform.posix.popen
import platform.posix.setenv
import platform.posix.system
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [TwoCards] with this test program started again on each side, under `unshare --user --map-root-user --net --mount`. A host without such
 * namespaces prints `SKIPPED-VACUOUS`, unless the lane sets `UDP_NETNS_EXPECTED=1`.
 */
internal class TwoCardsNetnsTest {
    @Test
    fun aConnectionIsOnTheNetworkThatIsChosenAndEndsWithIt() {
        if (getenv("TWO_CARDS") != null) return
        if (system("unshare --user --map-root-user --net --mount true") != 0) {
            if (getenv("UDP_NETNS_EXPECTED")?.toKString() == "1") fail("UDP_NETNS_EXPECTED=1 but this host refuses network namespaces")
            println("SKIPPED-VACUOUS: this host refuses unprivileged network namespaces")
            return
        }
        setenv("TWO_CARDS_SCRIPT", TwoCards.TOPOLOGY, 1)
        val again = "\"$(readlink /proc/${getpid()}/exe)\" '--ktest_filter=*TwoCardsNetnsTest.eitherSide'"
        val child = popen("unshare --user --map-root-user --net --mount sh -c \"\${TWO_CARDS_SCRIPT}\" $again 2>&1", "r")!!
        val said = StringBuilder()
        memScoped {
            val line = allocArray<ByteVar>(LINE)
            while (true) said.append((fgets(line, LINE, child) ?: break).toKString())
        }
        assertEquals(0, pclose(child), "the child failed:\n$said")
        assertTrue("TWO-CARDS done" in said, "the child proved nothing:\n$said")
    }

    /** What the test above starts; nothing when it is run by itself. */
    @Test
    fun eitherSide() {
        runBlocking {
            when (getenv("TWO_CARDS")?.toKString()) {
                "serves" -> TwoCards.serves()
                "dials" -> TwoCards.dials(kindsTold = true) { fclose(fopen(getenv("TWO_CARDS_PULL")!!.toKString(), "w")) }
                else -> Unit
            }
        }
    }

    private companion object {
        const val LINE = 4096
    }
}
