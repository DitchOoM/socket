package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job

/** The job tree under a test body's root, as a failure writes it. */
internal sealed interface JobsDump {
    /** [text]: one line per job, indented by depth: its name, its job class and its [JobState]. */
    class Walked(
        val text: String,
    ) : JobsDump

    /** The failure did not pass through a recorded body, so no root is owned. */
    data object NoRoot : JobsDump
}

/** Where a job is in its life, as `isActive`, `isCompleted` and `isCancelled` tell it. */
internal enum class JobState { NotStarted, Active, Cancelling, Completed, Cancelled }

internal fun stateOf(job: Job): JobState =
    when {
        job.isCompleted -> if (job.isCancelled) JobState.Cancelled else JobState.Completed
        job.isCancelled -> JobState.Cancelling
        job.isActive -> JobState.Active
        else -> JobState.NotStarted
    }

/** How many jobs a dump names; the rest are counted on a last line. */
internal const val MAX_JOBS = 2000

/** [root] and every job beneath it, depth first, each line `<indent><name> <JobClass> <state>`. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun jobTreeOf(root: Job): JobsDump.Walked {
    val text = StringBuilder()
    var seen = 0

    fun visit(
        job: Job,
        depth: Int,
    ) {
        if (seen++ < MAX_JOBS) {
            val name = (job as? CoroutineScope)?.coroutineContext?.get(CoroutineName)?.name ?: "unnamed"
            repeat(depth) { text.append("  ") }
            text
                .append(name)
                .append(' ')
                .append(job::class.simpleName ?: "anonymous")
                .append(' ')
                .append(stateOf(job))
                .append('\n')
        }
        for (child in job.children) visit(child, depth + 1)
    }
    visit(root, 0)
    if (seen > MAX_JOBS) text.append("+").append(seen - MAX_JOBS).append(" more\n")
    return JobsDump.Walked(text.toString())
}
