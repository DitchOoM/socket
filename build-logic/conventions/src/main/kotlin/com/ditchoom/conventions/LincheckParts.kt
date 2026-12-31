package com.ditchoom.conventions

import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.testing.Test
import java.io.File

/** What a class counts that `gradle/lincheck-seconds.txt` does not name. */
private const val UNLISTED_SECONDS = 10

/**
 * `-PlincheckPart=1/2`: this task runs one part of its module's model checks, for a CI job of its own. The classes are dealt out by the
 * seconds `gradle/lincheck-seconds.txt` has for them, the slowest first, each to the part with the least so far: parts of about equal time,
 * every class in exactly one, a new one too. Without the property the task runs them all.
 */
fun Test.lincheckPart(module: String) {
    val asked = project.providers.gradleProperty("lincheckPart").orNull ?: return
    val part = asked.substringBefore('/').toInt()
    val parts = asked.substringAfter('/').toInt()
    require(part in 1..parts) { "lincheckPart=$asked: a part from 1 to $parts" }
    val dirs: FileCollection = testClassesDirs
    val seconds: File = project.rootDir.resolve("gradle/lincheck-seconds.txt")
    inputs.file(seconds)
    val mine by lazy {
        val classes =
            dirs.asFileTree.files
                .mapTo(sortedSetOf()) { outerClass(it.name) }
                .filter { "Lincheck" in it }
        dealLincheck(classes, secondsOf(module, seconds.readLines()), parts)[part - 1]
    }
    include { it.isDirectory || outerClass(it.name) in mine }
}

internal fun outerClass(file: String): String = file.removeSuffix(".class").substringBefore('$')

internal fun secondsOf(
    module: String,
    lines: List<String>,
): Map<String, Int> =
    lines
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.split(' ') }
        .filter { it[0] == module }
        .associate { it[1] to it[2].toInt() }

/** [classes] in [parts] parts: the same for every job, whatever order they come in. */
internal fun dealLincheck(
    classes: Collection<String>,
    seconds: Map<String, Int>,
    parts: Int,
): List<Set<String>> {
    val dealt = List(parts) { mutableSetOf<String>() }
    val load = IntArray(parts)
    for (name in classes.distinct().sortedWith(compareByDescending<String> { seconds[it] ?: UNLISTED_SECONDS }.thenBy { it })) {
        val to = load.indices.minBy { load[it] }
        dealt[to] += name
        load[to] += seconds[name] ?: UNLISTED_SECONDS
    }
    return dealt
}
