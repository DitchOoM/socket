package com.ditchoom.http

import kotlin.jvm.JvmInline

/**
 * An HTTP version, `<major>.<minor>` with one digit each (RFC 9110 §2.5). Equal when both digits are.
 *
 * @throws VersionOutOfRange when a digit is outside `0..9`.
 */
@ExperimentalHttpApi
@JvmInline
public value class HttpVersion private constructor(
    private val digits: Int,
) {
    public val major: Int get() = digits / 10
    public val minor: Int get() = digits % 10

    override fun toString(): String = if (major >= 2) "HTTP/$major" else "HTTP/$major.$minor"

    public companion object {
        public val Http10: HttpVersion = HttpVersion(10)
        public val Http11: HttpVersion = HttpVersion(11)
        public val Http2: HttpVersion = HttpVersion(20)
        public val Http3: HttpVersion = HttpVersion(30)

        public fun of(
            major: Int,
            minor: Int,
        ): HttpVersion {
            if (major !in 0..9 || minor !in 0..9) throw VersionOutOfRange(major, minor)
            return HttpVersion(major * 10 + minor)
        }
    }
}

/** [HttpVersion.of] was given a digit outside `0..9`. */
@ExperimentalHttpApi
public class VersionOutOfRange(
    public val major: Int,
    public val minor: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "VersionOutOfRange($major.$minor)"
}
