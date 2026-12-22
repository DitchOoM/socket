package com.ditchoom.quic.quiche.tape

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** How the replay of one kept file went: [verdict] in words, after [asked] of the [held] calls. */
internal class Replayed(
    val verdict: String,
    val asked: Int,
    val held: Int,
)

/** Runs the test a kept tape names again, its core answered from the tape: what [TapeKeptReplayTests] and [EveryTapeReplaysTests] do. */
internal object TapeReplay {
    fun play(data: TapeData): Replayed {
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
        return Replayed(verdictOf(players, data, failure), players.sumOf { it.asked }, players.sumOf { it.data.records().size })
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

    private val BEFORE = setOf("Before", "BeforeEach", "BeforeTest")
    private val AFTER = setOf("After", "AfterEach", "AfterTest")
}
