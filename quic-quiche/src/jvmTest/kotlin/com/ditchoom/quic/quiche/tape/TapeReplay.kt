package com.ditchoom.quic.quiche.tape

import java.lang.reflect.Constructor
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
        val run = TestRun(type.getDeclaredConstructor().also { it.isAccessible = true }, type.getDeclaredMethod(methodName))
        val thread = Thread(run, "tape-replay").also { it.isDaemon = true }
        thread.start()
        // The verdict of a run that differs is known at the call that differs. What the test had waiting then is answered no more, so its
        // thread may never end: it is left behind.
        while (thread.isAlive && players.all { it.divergence == null }) thread.join(LOOK_EVERY_MILLIS)
        thread.join(LEFT_BEHIND_MILLIS)
        TapeBook.mode = was
        val failure = run.failure
        return Replayed(verdictOf(players, data, failure), players.sumOf { it.asked }, players.sumOf { it.data.records().size })
    }

    /** One run of a test method with what its class runs before and after each: how it failed, if it did. */
    private class TestRun(
        private val made: Constructor<*>,
        private val test: Method,
    ) : Runnable {
        @Volatile var failure: Throwable? = null
            private set

        override fun run() {
            val instance = made.newInstance()
            val type = instance.javaClass
            attempt {
                methodsNamed(type, BEFORE).forEach { it.invoke(instance) }
                test.also { it.isAccessible = true }.invoke(instance)
            }
            for (after in methodsNamed(type, AFTER)) attempt { after.invoke(instance) }
        }

        private fun attempt(step: () -> Unit) {
            try {
                step()
            } catch (e: InvocationTargetException) {
                if (failure == null) failure = e.targetException
            }
        }
    }

    private const val LOOK_EVERY_MILLIS = 20L
    private const val LEFT_BEHIND_MILLIS = 2_000L

    private fun verdictOf(
        players: List<TapePlayer>,
        data: TapeData,
        failure: Throwable?,
    ): String {
        for ((i, player) in players.withIndex()) {
            val which = if (players.size > 1) " of tape ${i + 1}" else ""
            when (val d = player.divergence) {
                is Divergence.Different -> return "DIFFERENT at call ${d.call}$which: ${d.text}${before(failure)}"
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

    /** What had failed when a run differed, unless the difference itself is the failure: a test that failed first goes another way from there. */
    private fun before(failure: Throwable?): String =
        if (failure == null || generateSequence(failure) { it.cause }.any { it is TapeDiverged }) {
            ""
        } else {
            "; the test had failed as `${TapeListener.failureSignature(failure)}`"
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
