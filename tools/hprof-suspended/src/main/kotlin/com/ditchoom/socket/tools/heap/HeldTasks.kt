package com.ditchoom.socket.tools.heap

import shark.HeapGraph
import shark.HeapObject
import shark.HeapObject.HeapInstance

private const val WORKER = "kotlinx.coroutines.scheduling.CoroutineScheduler\$Worker"
private const val TASK = "kotlinx.coroutines.scheduling.Task"
private const val CPU_ACQUIRED = "CPU_ACQUIRED"
private const val BLOCKING_SHIFT = 21
private const val CPU_PERMITS_SHIFT = 42
private const val COUNT_MASK = (1L shl BLOCKING_SHIFT) - 1

/** How deep [nameOfTask] follows a task's `continuation` fields to the context that names its coroutine. */
private const val MAX_HOPS = 8

/** A task in a scheduler worker's local queue, and whether that worker can run it. */
private sealed interface Held {
    val line: String

    /** Its worker may run it: a blocking task, or any task of a worker holding a CPU permit. */
    class Runnable(
        override val line: String,
    ) : Held

    /**
     * A CPU task in the queue of a worker without a CPU permit: that worker looks only for blocking tasks, so the task runs
     * only once a worker holding a permit runs out of every other task and steals it.
     */
    class Stranded(
        override val line: String,
    ) : Held
}

/**
 * Every task in a coroutine scheduler worker's local queue, per scheduler: the worker, its state, the coroutine each task
 * resumes, and a CPU task held by a worker without a CPU permit marked STRANDED.
 */
fun heldTasksIn(graph: HeapGraph): String {
    val workerClass = graph.findClassByName(WORKER) ?: return "scheduler queues: no coroutine scheduler worker in this heap\n"
    val text = StringBuilder()
    val bySchedulers = workerClass.instances.groupBy { it.objectField("this\$0")?.objectId }
    for ((_, workers) in bySchedulers) {
        val scheduler = workers.first().objectField("this\$0") as? HeapInstance ?: continue
        val control = scheduler.primitive("controlState")?.asLong ?: 0L
        val name = scheduler.objectField("schedulerName")?.let { (it as? HeapInstance)?.readAsJavaString() } ?: "unnamed"
        text.append("scheduler \"$name\": ${scheduler.primitive("corePoolSize")?.asInt} CPU permits, ")
        text.append("${control ushr CPU_PERMITS_SHIFT} free; ${control and COUNT_MASK} workers, ")
        text.append("${(control ushr BLOCKING_SHIFT) and COUNT_MASK} blocking tasks\n")
        for (worker in workers.sortedBy { threadNameOf(it) }) {
            val state = (worker.objectField("state") as? HeapInstance)?.get("java.lang.Enum", "name")?.value?.readAsJavaString() ?: "?"
            val held = tasksOf(worker).map { heldOf(it, state) }
            text.append("  ${threadNameOf(worker)} $state: ")
            if (held.isEmpty()) text.append("holds nothing\n") else text.append("holds ${held.size}\n")
            for (task in held) text.append("    ").append(task.line).append('\n')
        }
    }
    return text.toString()
}

private fun heldOf(
    task: HeapInstance,
    workerState: String,
): Held {
    val blocking = task[TASK, "taskContext"]?.value?.asBoolean == true
    val what = "${task.instanceClassSimpleName} resuming \"${nameOfTask(task)}\""
    return when {
        blocking -> Held.Runnable("blocking $what")
        workerState == CPU_ACQUIRED -> Held.Runnable("cpu $what")
        else -> Held.Stranded("STRANDED cpu $what: its worker holds no CPU permit and runs only blocking tasks")
    }
}

/** The worker's `lastScheduledTask`, then its ring buffer's tasks. */
private fun tasksOf(worker: HeapInstance): List<HeapInstance> {
    val queue = worker.objectField("localQueue") as? HeapInstance ?: return emptyList()
    val last = listOfNotNull(queue.objectField("lastScheduledTask") as? HeapInstance)
    val buffer = queue.objectField("buffer") as? HeapInstance
    val array = buffer?.objectField("array") as? HeapObject.HeapObjectArray
    val queued =
        array
            ?.readElements()
            ?.mapNotNull { it.asObject as? HeapInstance }
            ?.toList()
            .orEmpty()
    return last + queued
}

/** The coroutine name in the context of the continuation [task] resumes, following its `continuation` fields. */
private fun nameOfTask(task: HeapInstance): String {
    var at: HeapInstance? = task
    repeat(MAX_HOPS) {
        val current = at ?: return "unnamed"
        val context = current.objectField("context") ?: current.objectField("_context")
        if (context != null) return contextName(context)
        at = current.objectField("continuation") as? HeapInstance
    }
    return "unnamed"
}

private fun threadNameOf(worker: HeapInstance): String = worker["java.lang.Thread", "name"]?.value?.readAsJavaString() ?: "unnamed"

/** A field by its source name, also under the `$volatile` name atomicfu gives a field it rewrites. */
private fun HeapInstance.field(name: String) = readFields().firstOrNull { it.name == name || it.name == "$name\$volatile" }

private fun HeapInstance.objectField(name: String): HeapObject? = field(name)?.value?.asObject

private fun HeapInstance.primitive(name: String) = field(name)?.value
