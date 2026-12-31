@file:MustUseReturnValues

package com.ditchoom.file.path

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/**
 * Where a file or directory is, as text: `/` separates segments, whichever platform this runs on (an engine maps it to the
 * platform's own). Made only by [of] and [resolve], which refuse text no file system can hold, so a [FilePath] in hand is
 * never one an operation must check for validity.
 *
 * A path is a name, not a handle: nothing says it exists, and two paths of different spelling may reach one file.
 */
@JvmInline
public value class FilePath private constructor(
    public val text: String,
) {
    /** Whether it starts at the root, `/`. */
    public val isAbsolute: Boolean get() = text.startsWith(SEPARATOR)

    /** Its segments in order, without the root: `/a/b/c.txt` is `a`, `b`, `c.txt`. `.` segments and empty ones are not kept. */
    public val segments: List<String> get() = text.split(SEPARATOR).filter { it.isNotEmpty() && it != "." }

    /** The last segment: the file's own name; empty for the root. */
    public val name: String get() = segments.lastOrNull().orEmpty()

    /** The directory this path is in, as far as the path names it. */
    public val parent: FilePathParent
        get() {
            val parts = segments
            if (parts.size <= 1) {
                return when {
                    !isAbsolute -> FilePathParent.Unnamed
                    parts.isEmpty() -> FilePathParent.NoneAboveRoot
                    else -> FilePathParent.Directory(Root)
                }
            }
            return FilePathParent.Directory(FilePath((if (isAbsolute) SEPARATOR else "") + parts.dropLast(1).joinToString(SEPARATOR)))
        }

    /**
     * The path of [child] inside this one: one segment or several, relative. A child that starts at the root, or climbs out
     * with `..`, is refused: a join never escapes its directory.
     */
    public fun resolve(child: String): Outcome<FilePath, InvalidPath> {
        if (child.startsWith(SEPARATOR)) return Outcome.failed(InvalidPath(PathProblem.EscapesDirectory))
        if (child.split(SEPARATOR).any { it == ".." }) return Outcome.failed(InvalidPath(PathProblem.EscapesDirectory))
        return of(if (text.endsWith(SEPARATOR)) text + child else "$text$SEPARATOR$child")
    }

    override fun toString(): String = text

    public companion object {
        public const val SEPARATOR: String = "/"

        /** The root directory. */
        public val Root: FilePath = FilePath(SEPARATOR)

        /**
         * [text] as a path, or why it is not one: empty, holding a NUL (no platform's path can), or text that is not
         * Unicode (a lone surrogate, which no UTF-8 file name carries and a `?` would silently stand in for).
         */
        public fun of(text: String): Outcome<FilePath, InvalidPath> {
            if (text.isEmpty()) return Outcome.failed(InvalidPath(PathProblem.Empty))
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\u0000' -> return Outcome.failed(InvalidPath(PathProblem.ContainsNul))
                    c.isHighSurrogate() ->
                        if (i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                            i++
                        } else {
                            return Outcome.failed(InvalidPath(PathProblem.NotUnicode))
                        }
                    c.isLowSurrogate() -> return Outcome.failed(InvalidPath(PathProblem.NotUnicode))
                }
                i++
            }
            return Outcome.ok(FilePath(text))
        }
    }
}

/** Text that is no [FilePath], for [why]: what [FilePath.of] and [FilePath.resolve] answer, and nothing else does. */
@Value
@OptIn(ProtocolAuthor::class)
public class InvalidPath(
    public val why: PathProblem,
) : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/InvalidPath(why=$why)"
}

/** Why text is not a [FilePath]. */
public enum class PathProblem {
    /** No characters. */
    Empty,

    /** A NUL character, which ends a path on every platform. */
    ContainsNul,

    /** A lone surrogate: not Unicode text, so not a name any UTF-8 file system holds. */
    NotUnicode,

    /** A child that started at the root or climbed out of its directory with `..`. */
    EscapesDirectory,
}

/** The directory a [FilePath] is in: the answer of [FilePath.parent]. */
public sealed interface FilePathParent {
    /** The directory [path]. */
    @Value
    public class Directory(
        public val path: FilePath,
    ) : FilePathParent

    /** The path is relative and one segment long: it is in the directory relative paths are taken from, which it does not name. */
    public data object Unnamed : FilePathParent

    /** The path is the root, which is in no directory. */
    public data object NoneAboveRoot : FilePathParent
}
