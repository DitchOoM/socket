package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import kotlin.jvm.JvmInline

/**
 * Where a file or directory is, as text: `/` separates segments, whichever platform this runs on (an engine maps it to the
 * platform's own). Made only by [of] and [resolve], which refuse text no file system can hold, so a [FilePath] in hand is
 * never one an operation must check for validity.
 *
 * A path is a name, not a handle: nothing says it exists, and two paths of different spelling may reach one file.
 */
@ExperimentalIoApi
@JvmInline
value class FilePath private constructor(
    val text: String,
) {
    /** Whether it starts at the root, `/`. */
    val isAbsolute: Boolean get() = text.startsWith(SEPARATOR)

    /** Its segments in order, without the root: `/a/b/c.txt` is `a`, `b`, `c.txt`. `.` segments and empty ones are not kept. */
    val segments: List<String> get() = text.split(SEPARATOR).filter { it.isNotEmpty() && it != "." }

    /** The last segment: the file's own name; empty for the root. */
    val name: String get() = segments.lastOrNull().orEmpty()

    /** The directory this path is in, or null for the root and for a path of one relative segment. */
    val parent: FilePath?
        get() {
            val parts = segments
            if (parts.size <= 1) return if (isAbsolute && parts.isNotEmpty()) Root else null
            return FilePath((if (isAbsolute) SEPARATOR else "") + parts.dropLast(1).joinToString(SEPARATOR))
        }

    /**
     * The path of [child] inside this one: one segment or several, relative. A child that starts at the root, or climbs out
     * with `..`, is refused: a join never escapes its directory.
     */
    fun resolve(child: String): Outcome<FilePath> {
        if (child.startsWith(SEPARATOR)) return Outcome.failed(FileFailure.InvalidPath(PathProblem.EscapesDirectory))
        if (child.split(SEPARATOR).any { it == ".." }) return Outcome.failed(FileFailure.InvalidPath(PathProblem.EscapesDirectory))
        return of(if (text.endsWith(SEPARATOR)) text + child else "$text$SEPARATOR$child")
    }

    override fun toString(): String = text

    companion object {
        const val SEPARATOR: String = "/"

        /** The directory relative paths start from. */
        internal val Here: FilePath = FilePath(".")

        /** The root directory. */
        val Root: FilePath = FilePath(SEPARATOR)

        /**
         * [text] as a path, or why it is not one: empty, holding a NUL (no platform's path can), or text that is not
         * Unicode (a lone surrogate, which no UTF-8 file name carries and a `?` would silently stand in for).
         */
        fun of(text: String): Outcome<FilePath> {
            if (text.isEmpty()) return Outcome.failed(FileFailure.InvalidPath(PathProblem.Empty))
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\u0000' -> return Outcome.failed(FileFailure.InvalidPath(PathProblem.ContainsNul))
                    c.isHighSurrogate() ->
                        if (i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                            i++
                        } else {
                            return Outcome.failed(FileFailure.InvalidPath(PathProblem.NotUnicode))
                        }
                    c.isLowSurrogate() -> return Outcome.failed(FileFailure.InvalidPath(PathProblem.NotUnicode))
                }
                i++
            }
            return Outcome.ok(FilePath(text))
        }
    }
}

/** Why text is not a [FilePath]. */
@ExperimentalIoApi
enum class PathProblem {
    /** No characters. */
    Empty,

    /** A NUL character, which ends a path on every platform. */
    ContainsNul,

    /** A lone surrogate: not Unicode text, so not a name any UTF-8 file system holds. */
    NotUnicode,

    /** A child that started at the root or climbed out of its directory with `..`. */
    EscapesDirectory,
}
