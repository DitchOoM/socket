package com.ditchoom.testkit.flight

import java.util.concurrent.ConcurrentHashMap

/** One look at the threads of the running loops, as this runtime lets a program look at another thread. */
internal interface LoopThreads {
    /** The loops of [names] whose thread is in a blocking call at this moment. */
    fun blockedOf(names: List<String>): List<BlockedOnLoop>
}

/** This runtime's look. [betweenReads] runs between the look at a blocked loop and the read of its monitor's holder, where holders can be read. */
internal expect fun loopThreads(betweenReads: () -> Unit): LoopThreads

/**
 * The look through [Thread] itself, for a runtime without `java.lang.management` (Android): each loop's own stack and state. It says
 * nothing of monitors, so a loop that waits for a contended `synchronized` is not found; every other blocking call shows in its stack.
 */
internal class PlainLoopThreads : LoopThreads {
    private val threads = ConcurrentHashMap<String, Thread>()

    override fun blockedOf(names: List<String>): List<BlockedOnLoop> =
        names.mapNotNull { name ->
            val thread =
                threads[name]?.takeIf { it.isAlive }
                    ?: threadsOfLoop(name).firstOrNull()?.also { threads[name] = it }
                    ?: return@mapNotNull null
            val before = thread.state
            val stack = thread.stackTrace.take(LOOP_STACK_DEPTH)
            // Two reads: a state that changed meanwhile belongs to another moment, and a wait that lasts is seen again.
            if (thread.state != before) return@mapNotNull null
            blockingCallOf(before, stack.map { it.className + "." + it.methodName }, MonitorOwner.NoJavaMonitor)
                ?.let { BlockedOnLoop(name, it, stack.map { frame -> frame.toString() }) }
        }
}

/**
 * The loop's thread, or none when it has not started or has ended. The coroutine debug probes append ` @coroutine#<n>` to the name of a thread while it runs a coroutine, so a loop
 * first looked for while its thread runs one is not found by its plain name: its renamed thread is the same thread.
 */
internal fun threadsOfLoop(name: String): List<Thread> =
    Thread
        .getAllStackTraces()
        .keys
        .filter { it.name == name || it.name.startsWith("$name @coroutine#") }
