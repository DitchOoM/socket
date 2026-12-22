package com.ditchoom.quic.quiche.tape

import org.junit.Assume
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.test.Test
import kotlin.test.fail

/**
 * `./gradlew replayRecording -Pfile=<a .tape-N.qtape of a failed QUIC test>` runs that test again here, with the core answered from the
 * tape instead of from quiche; every other run skips it (gradle/failure-evidence.gradle.kts).
 *
 * The test's own body runs as it was written (its link, its clock, its writes and reads), on its one thread. What quiche answered to
 * each call comes from the tape, and the ids, tokens and keys the core draws are swapped for the tape's by order, so the datagrams the
 * two ends hand each other carry the ids each end expects. The verdict is one line:
 *
 * ```
 * REPLAY RESULT same                      the same failure again: the core asked for what the tape holds, and the test failed as it did
 * REPLAY RESULT DIFFERENT at call 4812    the core asked for something else than the tape holds there (named), or stopped early
 * REPLAY RESULT followed, no failure      every call matched and the test passed: the cause is outside the tape
 * ```
 *
 * A tape that was cut at its cap is followed to the cut: `REPLAY RESULT followed to the cut at call N`, with how many later calls it lost.
 * A tape that two threads wrote at once is refused by name: [TapeData.refusal].
 */
class TapeKeptReplayTests {
    @Test
    fun theKeptTapeReplays() {
        val path = System.getProperty("core.replay.file").orEmpty()
        Assume.assumeTrue("no recording was given (-Pfile=<path>)", path.endsWith(".qtape"))
        val data = TapeData.decode(File(path).readBytes())
        val name = File(path).name
        val refusal = data.refusal()
        if (refusal.isNotEmpty()) {
            println("REPLAY RESULT refused ($name): $refusal")
            fail("the tape cannot be replayed: $refusal")
        }
        val className = checkNotNull(data.header["class"]) { "the tape names no test class" }
        val methodName = checkNotNull(data.header["method"]) { "the tape names no test method" }
        val type = Class.forName(className)
        val players = data.tapes().map { TapePlayer(it) }
        val was = TapeBook.mode
        TapeBook.mode = TapeMode.Replay(players)
        var failure: Throwable? = null
        try {
            val test = type.getDeclaredMethod(methodName).also { it.isAccessible = true }
            val instance = type.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
            try {
                methodsNamed(type, BEFORE).forEach { it.invoke(instance) }
                test.invoke(instance)
                println("REPLAY ran ${type.name}.${test.name}, the player was asked ${players.sumOf { it.asked }} times")
            } catch (e: InvocationTargetException) {
                failure = e.targetException
            } finally {
                for (after in methodsNamed(type, AFTER)) {
                    try {
                        after.invoke(instance)
                    } catch (e: InvocationTargetException) {
                        if (failure == null) failure = e.targetException
                    }
                }
            }
        } finally {
            TapeBook.mode = was
        }
        val verdict = verdictOf(players, data, failure)
        println(
            "REPLAY RESULT $verdict ($name: $className.$methodName, ${players.sumOf { it.asked }} of ${players.sumOf {
                it.data
                    .records()
                    .size
            }} calls asked for)",
        )
        val marker = System.getProperty("core.replay.marker").orEmpty()
        if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played quic tape\n")
        if (verdict.startsWith("DIFFERENT")) fail(verdict)
    }

    private fun verdictOf(
        players: List<TapePlayer>,
        data: TapeData,
        failure: Throwable?,
    ): String {
        for ((i, player) in players.withIndex()) {
            val which = if (players.size > 1) " of tape ${i + 1}" else ""
            when (val d = player.divergence) {
                is Divergence.Different -> return "DIFFERENT at call ${d.call}$which: ${d.text}"
                is Divergence.Cut -> return "followed to the cut at call ${d.call}$which: ${d.text}"
                null -> Unit
            }
        }
        for ((i, player) in players.withIndex()) {
            val rest = player.unplayed()
            if (rest.isEmpty()) continue
            val which = if (players.size > 1) " of tape ${i + 1}" else ""
            val signature = TapeListener.failureSignature(failure)
            val ended = if (failure == null) "the test ended without a failure" else "the test ended with `$signature`"
            failure?.printStackTrace(System.out)
            return "DIFFERENT at call ${player.asked + 1}$which: $rest; $ended"
        }
        val recorded = data.header["failure"].orEmpty()
        val now = TapeListener.failureSignature(failure)
        return when {
            failure == null -> "followed, no failure"
            TapeListener.comparable(now) == TapeListener.comparable(recorded) -> "same"
            else ->
                "DIFFERENT at call ${players.last().asked}: the whole tape was followed, and the test failed as `$now`; " +
                    "it failed as `$recorded` when recorded"
        }
    }

    private fun methodsNamed(
        type: Class<*>,
        names: Set<String>,
    ): List<Method> =
        generateSequence(type) { it.superclass }
            .toList()
            .reversed()
            .flatMap { it.declaredMethods.asList() }
            .filter { m -> m.parameterCount == 0 && m.annotations.any { it.annotationClass.java.simpleName in names } }
            .onEach { it.isAccessible = true }

    private companion object {
        val BEFORE = setOf("Before", "BeforeEach", "BeforeTest")
        val AFTER = setOf("After", "AfterEach", "AfterTest")
    }
}
