package com.ditchoom.file

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext

/** A lane's threads that do nothing until a test says so, on the test's own thread: what ran and what did not is never a race. */
internal class HeldLane : CoroutineDispatcher() {
    private val asked = ArrayDeque<Runnable>()

    val waiting: Int get() = asked.size

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = asked.addLast(block)

    /** Runs the call that waits longest. */
    fun runOne() = asked.removeFirst().run()

    fun runAll() {
        while (asked.isNotEmpty()) runOne()
    }

    /** Runs whatever is asked for until [job] is over. */
    suspend fun finish(job: Job) {
        while (!job.isCompleted) {
            runAll()
            yield()
        }
    }
}
