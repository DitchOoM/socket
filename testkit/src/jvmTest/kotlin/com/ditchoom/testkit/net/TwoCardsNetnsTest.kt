package com.ditchoom.testkit.net

import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [TwoCards] with a child JVM on each side, under `unshare --user --map-root-user --net --mount`: no sudo, nothing changed outside. A host
 * without such namespaces prints `SKIPPED-VACUOUS`, unless the lane sets `UDP_NETNS_EXPECTED=1`.
 */
internal class TwoCardsNetnsTest {
    private fun skipOrFail(why: String) {
        if (System.getenv("UDP_NETNS_EXPECTED") == "1" && System.getProperty("os.name") == "Linux") fail("UDP_NETNS_EXPECTED=1 but: $why")
        println("SKIPPED-VACUOUS: $why")
    }

    @Test
    fun aConnectionIsOnTheNetworkThatIsChosenAndEndsWithIt() {
        if (System.getProperty("os.name") != "Linux") {
            skipOrFail("no unprivileged network namespaces here")
            return
        }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command =
            listOf("unshare", "--user", "--map-root-user", "--net", "--mount", "sh", "-c", TwoCards.TOPOLOGY, java) +
                listOf("-cp", System.getProperty("java.class.path"), TwoCardsChild::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroy()
            fail("the child did not end in 120 s:\n$output")
        }
        if (process.exitValue() != 0 && output.contains("unshare:")) {
            skipOrFail("this host refuses unprivileged network namespaces: ${output.take(300)}")
            return
        }
        assertEquals(0, process.exitValue(), "the child failed:\n$output")
        assertTrue("TWO-CARDS done" in output, "the child proved nothing:\n$output")
    }
}

/** Either side of [TwoCardsNetnsTest]. */
internal object TwoCardsChild {
    @JvmStatic
    fun main(args: Array<String>) {
        runBlocking {
            when (System.getenv("TWO_CARDS")) {
                "serves" -> TwoCards.serves()
                "dials" -> TwoCards.dials(kindsTold = false) { check(File(System.getenv("TWO_CARDS_PULL")).createNewFile()) }
                else -> error("run by TwoCardsNetnsTest")
            }
        }
        Runtime.getRuntime().halt(0)
    }
}
