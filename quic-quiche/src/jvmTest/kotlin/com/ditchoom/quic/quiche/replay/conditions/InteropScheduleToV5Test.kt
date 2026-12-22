package com.ditchoom.quic.quiche.replay.conditions

import java.io.File
import kotlin.test.Test

/**
 * The converter of `scripts/interop-to-sim`: reads the schedule text the capture reader wrote (`INTEROP_SCHEDULE_IN`) and writes the
 * `socket-recording v5` file (`INTEROP_SCHEDULE_OUT`) made at the commit `INTEROP_COMMIT` names. A person runs it through the script
 * and commits the file: no test records by itself. Skipped unless the three variables are set.
 */
class InteropScheduleToV5Test {
    @Test
    fun writeTheRecording() {
        val input = System.getenv("INTEROP_SCHEDULE_IN")?.takeIf { it.isNotBlank() } ?: return
        val output = System.getenv("INTEROP_SCHEDULE_OUT")?.takeIf { it.isNotBlank() } ?: return
        val commit =
            System.getenv("INTEROP_COMMIT")?.takeIf { it.isNotBlank() } ?: error("INTEROP_COMMIT names the commit the file is made at")
        val text = File(input).readText()
        val file = InteropScheduleRecording.write(InteropCellReplay.parseText(text), commit, sha256(text))
        File(output).also { it.parentFile?.mkdirs() }.writeBytes(file)
        println("interop schedule recording: ${file.size} bytes -> $output")
    }

    companion object {
        fun sha256(text: String): String =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
