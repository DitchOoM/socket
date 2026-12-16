package com.ditchoom.sansio

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The proof that real bytes cannot be recorded by accident: the line that turns replay recording on is handed to the compiler,
 * which refuses it without the opt-in, and refuses a recorder that does not keep the start (its recording could not replay),
 * while the same line with both is accepted (the control), so a refusal is the types' and not a typo's.
 */
class ReplayDoesNotCompileTest {
    private val prelude = "package probe\nimport com.ditchoom.sansio.*\nimport com.ditchoom.buffer.BufferFactory\n"

    @Test
    fun theControlCompiles() {
        val r =
            CompileProbe.compile(
                prelude +
                    "@OptIn(RecordsRealBytes::class)\n" +
                    "fun f(recorder: Recorder<FromStart>, clock: Clock, memory: BufferFactory) = Replaying.of(recorder, clock, memory)\n",
            )
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    @Test
    fun recordingRealBytesNeedsTheExplicitChoice() {
        val r =
            CompileProbe.compile(
                prelude +
                    "fun f(recorder: Recorder<FromStart>, clock: Clock, memory: BufferFactory) = Replaying.of(recorder, clock, memory)\n",
            )
        val refused = assertIs<CompileProbe.Result.Refused>(r)
        assertTrue("RecordsRealBytes" in refused.messages, refused.messages)
    }

    @Test
    fun aRecorderOfTheLastFactsCannotRecordAReplay() {
        val r =
            CompileProbe.compile(
                prelude +
                    "@OptIn(RecordsRealBytes::class)\n" +
                    "fun f(recorder: Recorder<Latest>, clock: Clock, memory: BufferFactory) = Replaying.of(recorder, clock, memory)\n",
            )
        assertIs<CompileProbe.Result.Refused>(r)
    }
}
