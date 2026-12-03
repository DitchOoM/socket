package com.ditchoom.socket.tools.heap

import shark.HeapObject
import shark.HeapObject.HeapInstance
import shark.HprofHeapGraph.Companion.openHeapGraph
import java.io.File

private const val BASE_CONTINUATION = "kotlin.coroutines.jvm.internal.BaseContinuationImpl"
private const val CONTINUATION_IMPL = "kotlin.coroutines.jvm.internal.ContinuationImpl"
private const val COMPLETED = "kotlin.coroutines.jvm.internal.CompletedContinuation"
private const val RESTRICTED = "kotlin.coroutines.jvm.internal.RestrictedContinuationImpl"
private const val ABSTRACT_COROUTINE = "kotlinx.coroutines.AbstractCoroutine"
private const val COMBINED_CONTEXT = "kotlin.coroutines.CombinedContext"
private const val COROUTINE_NAME = "kotlinx.coroutines.CoroutineName"

/** How deep a chain is followed: deeper is a cycle no live heap holds. */
private const val MAX_FRAMES = 1000

/** What became of one heap dump. */
sealed interface Analyzed {
    val hprof: File

    /** [suspended] lists its suspended coroutines. */
    class Written(
        override val hprof: File,
        val suspended: File,
    ) : Analyzed

    /** It could not be read: [cause]. */
    class Failed(
        override val hprof: File,
        val cause: Exception,
    ) : Analyzed
}

/** Writes `<method>.suspended.txt` beside every `.hprof` under [flight] and names it in [flight]'s manifest beside the dump. */
fun analyzeHeaps(
    flight: File,
    sites: FrameSites,
): List<Analyzed> =
    flight
        .walkTopDown()
        .filter { it.isFile && it.extension == "hprof" }
        .sortedBy { it.path }
        .map { hprof ->
            try {
                val suspended = File(hprof.parentFile, hprof.nameWithoutExtension + ".suspended.txt")
                suspended.writeText(suspendedIn(hprof, sites))
                nameInManifest(flight, hprof, suspended)
                Analyzed.Written(hprof, suspended)
            } catch (unread: Exception) {
                Analyzed.Failed(hprof, unread)
            }
        }.toList()

/**
 * Every coroutine suspended in [hprof]: per coroutine, its frames innermost first, each `at owner.method(file:line)` from
 * the frame's state-machine label and its class's debug metadata in [sites]. A frame is a continuation that has a caller
 * and has not completed; its chain follows `completion` out to the coroutine that owns it. Then [heldTasksIn]: a coroutine
 * resumed but never run sits in a scheduler worker's queue, not in a chain.
 */
fun suspendedIn(
    hprof: File,
    sites: FrameSites,
): String =
    hprof.openHeapGraph().use { graph ->
        val base =
            graph.findClassByName(BASE_CONTINUATION) ?: return "suspended coroutines in ${hprof.name}: no continuation class is loaded\n"
        val frames = graph.instances.filter { it.instanceOf(base) && isSuspended(it) }.toList()
        val callers = frames.mapNotNull { completionOf(it)?.objectId }.toSet()
        val chains =
            frames
                .filter { it.objectId !in callers }
                .map { innermost -> chainOf(innermost, base, sites) }
                .sortedWith(compareBy({ it.first() }, { it.getOrElse(1) { "" } }))
        val text = StringBuilder()
        text.append("suspended coroutines in ${hprof.name}: ${chains.size} chains, ${frames.size} frames; innermost frame first\n")
        for (chain in chains) {
            text.append(chain.first()).append('\n')
            for (frame in chain.drop(1)) text.append("  at ").append(frame).append('\n')
        }
        text.append(heldTasksIn(graph))
        text.toString()
    }

/**
 * A coroutine's continuation with a caller that has not completed: a template lambda has no caller, a finished one is
 * marked completed, and a restricted one is a `sequence {}` builder's, which no dispatcher ever resumes.
 */
private fun isSuspended(continuation: HeapInstance): Boolean {
    if (completionOf(continuation) == null || continuation.instanceOf(RESTRICTED)) return false
    val intercepted = continuation[CONTINUATION_IMPL, "intercepted"]?.value?.asObject
    return !(intercepted is HeapInstance && intercepted.instanceClassName == COMPLETED)
}

private fun completionOf(continuation: HeapInstance): HeapObject? = continuation[BASE_CONTINUATION, "completion"]?.value?.asObject

/** The owner's line, then a frame per continuation from [innermost] out. */
private fun chainOf(
    innermost: HeapInstance,
    base: HeapObject.HeapClass,
    sites: FrameSites,
): List<String> {
    val frames = ArrayList<String>()
    var at: HeapObject? = innermost
    while (at is HeapInstance && at.instanceOf(base) && frames.size < MAX_FRAMES) {
        frames += frameOf(at, sites)
        at = completionOf(at)
    }
    return listOf(ownerOf(at)) + frames
}

private fun frameOf(
    continuation: HeapInstance,
    sites: FrameSites,
): String {
    val label =
        continuation
            .readFields()
            .firstOrNull { it.name == "label" }
            ?.value
            ?.asInt ?: 0
    return when (val site = sites.siteOf(continuation.instanceClassName)) {
        is DebugSite.Found -> site.frameAt(label)
        is DebugSite.Missing -> "${continuation.instanceClassName} (label $label, no debug metadata)"
    }
}

/** `coroutine "<name>" <Class>` for a coroutine, the class of anything else a chain ends at. */
private fun ownerOf(owner: HeapObject?): String =
    when {
        owner is HeapInstance && owner.instanceOf(ABSTRACT_COROUTINE) ->
            "coroutine \"${contextName(owner[ABSTRACT_COROUTINE, "context"]?.value?.asObject)}\" ${owner.instanceClassSimpleName}"
        owner is HeapInstance -> "ends at ${owner.instanceClassName}"
        else -> "ends at a continuation with no caller"
    }

/** The `CoroutineName` in a coroutine context, `unnamed` without one. */
internal fun contextName(context: HeapObject?): String {
    var at = context
    while (at is HeapInstance) {
        val element = if (at.instanceClassName == COMBINED_CONTEXT) at[COMBINED_CONTEXT, "element"]?.value?.asObject else at
        if (element is HeapInstance && element.instanceClassName == COROUTINE_NAME) {
            return element[COROUTINE_NAME, "name"]?.value?.readAsJavaString() ?: "unnamed"
        }
        at = if (at.instanceClassName == COMBINED_CONTEXT) at[COMBINED_CONTEXT, "left"]?.value?.asObject else null
    }
    return "unnamed"
}

/** Adds [suspended] after [hprof] in every line of [flight]'s manifest that names the dump. */
private fun nameInManifest(
    flight: File,
    hprof: File,
    suspended: File,
) {
    val manifest = File(flight, "manifest.jsonl")
    if (!manifest.isFile) return
    val dump = hprof.relativeTo(flight).invariantSeparatorsPath
    val listed = suspended.relativeTo(flight).invariantSeparatorsPath
    val named = Regex("\"([^\"]*/)?" + Regex.escape(dump) + "\"")
    val lines =
        manifest.readLines().map { line ->
            if (listed in line) line else named.replace(line) { "${it.value},\"${it.groupValues[1]}$listed\"" }
        }
    manifest.writeText(lines.joinToString("\n", postfix = "\n"))
}
