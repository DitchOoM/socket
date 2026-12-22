package com.ditchoom.quic.quiche.tape

import org.junit.Assume
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every tape under the folder `-Pquic.tape.replay=<folder>` names replays to its last call. A run with `-Pquic.tape.keep=<folder>` writes the
 * tape of each test there, the passing ones too, so the two together say which tests a tape of theirs would reproduce, on this machine
 * or on another. Every other run skips it.
 */
class EveryTapeReplaysTests {
    @Test
    fun everyTapeOfTheFolderReplaysToItsLastCall() {
        val folder = System.getProperty("quic.tape.replay").orEmpty()
        Assume.assumeTrue("no folder was given (-Pquic.tape.replay=<folder>)", folder.isNotEmpty())
        val files =
            File(folder)
                .walkTopDown()
                .filter { it.name.endsWith(".qtape") }
                .sortedBy { it.path }
                .toList()
        val other = ArrayList<String>()
        for (file in files) {
            val data = TapeData.decode(file.readBytes())
            val refusal = data.refusal()
            val verdict = if (refusal.isEmpty()) TapeReplay.play(data).verdict else "refused: $refusal"
            val line = "REPLAY ${data.header["class"]?.substringAfterLast('.')}.${data.header["method"]}: $verdict"
            println(line)
            File(folder, "verdicts.txt").appendText(line + "\n")
            if (verdict != "followed, no failure" && verdict != "same") other += "${file.name}: $verdict"
        }
        println("REPLAYED ${files.size} tapes, ${other.size} not to their last call")
        assertEquals("", other.joinToString("\n"))
    }
}
