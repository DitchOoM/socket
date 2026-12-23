package com.ditchoom.quic.quiche

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A load builds every handle of the FFM binding, so a loop's first call of anything waits for nobody. Only a process that never
 * called can show it, so [FfmFirstUseChild] runs in one of its own.
 */
class FfmFirstUseTests {
    @Test
    fun aLoadLinksEveryDowncall() = childSays("LINKED", "unlinked after the load: ")

    @Test
    fun twoLoopsFirstCallsWaitForNoHandleAnotherThreadBuilds() = childSays("CALLED", "a loop's first call: ")

    private fun childSays(
        expected: String,
        line: String,
    ) {
        if (System.getProperty("quiche.expectedJvmBackend") != "ffm") return
        // A file and not the command line: this classpath is longer than Windows takes.
        val arguments = File.createTempFile("ffm-first-use", ".args").apply { deleteOnExit() }
        arguments.writeText(
            listOf(
                "--enable-native-access=ALL-UNNAMED",
                "--add-opens java.base/java.nio=ALL-UNNAMED",
                "--add-opens java.base/jdk.internal.foreign=ALL-UNNAMED",
                "--add-opens java.base/jdk.internal.misc=ALL-UNNAMED",
                "-cp \"${System.getProperty("java.class.path").replace("\\", "\\\\")}\"",
                "com.ditchoom.quic.quiche.FfmFirstUseChildKt",
            ).joinToString("\n"),
        )
        val process =
            ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "@" + arguments.path)
                .redirectErrorStream(true)
                .start()
        val said = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the child did not end: $said")
        assertEquals(line + expected, said.lines().firstOrNull { it.startsWith(line) }, said)
    }
}
