package com.ditchoom.tcp

/**
 * The errno behind a JDK socket exception's message.
 *
 * The JDK builds that message from the C library's own `strerror_r(errno)` plus a fixed suffix (OpenJDK `jni_util_md.c`
 * `getErrorString`, `jni_util.c` `JNU_ThrowByNameWithMessageAndLastError`: `" (connect failed)"`), and the JVM calls
 * `setlocale(LC_ALL, "")` at start (`java_props_md.c`), so on glibc with a non-English `LC_MESSAGES` and the libc catalogs
 * installed the text is translated. This table is that same call, made once in the same process, so it holds the same
 * words. [errnoOf] compares a message's prefix to them.
 *
 * Linux only: bionic (Android) and Darwin's libc have English-only texts, and Windows' JDK text is its own table, so those
 * hosts are [NotLocalized] and the mapping reads the English words there. A Linux JVM whose natives did not load is
 * [Unavailable], which names why; the mapper then falls back to the English words and says so in the failure's detail.
 */
internal sealed interface JdkErrnoTable {
    /** The errno [message] starts with the text of, or [NO_ERRNO]. A match ends at the message's end or before the JDK's `" ("` suffix. */
    fun errnoOf(message: String): Int

    /** The texts of this process's libc, one per errno in [LINUX_ERRNOS]. */
    class Built(
        private val texts: Array<String>,
        private val errnos: IntArray,
    ) : JdkErrnoTable {
        override fun errnoOf(message: String): Int {
            for (i in texts.indices) {
                val text = texts[i]
                if (message.startsWith(text) && (message.length == text.length || message.startsWith(" (", text.length))) return errnos[i]
            }
            return NO_ERRNO
        }
    }

    /** This host's libc text is not translated (or is not the JDK's text): nothing to look up. */
    data object NotLocalized : JdkErrnoTable {
        override fun errnoOf(message: String): Int = NO_ERRNO
    }

    /** A Linux JVM whose natives could not give the table; [reason] is the load refusal. */
    class Unavailable(
        val reason: String,
    ) : JdkErrnoTable {
        override fun errnoOf(message: String): Int = NO_ERRNO
    }

    companion object {
        /** errno 0 is "no error", so it can never be a match. */
        const val NO_ERRNO = 0

        const val EPERM = 1
        const val EACCES = 13
        const val EINVAL = 22
        const val EPIPE = 32
        const val ENETDOWN = 100
        const val ENETUNREACH = 101
        const val ECONNABORTED = 103
        const val ECONNRESET = 104
        const val ETIMEDOUT = 110
        const val ENFILE = 23
        const val EMFILE = 24
        const val EADDRINUSE = 98
        const val EADDRNOTAVAIL = 99
        const val ENOTCONN = 107
        const val ECONNREFUSED = 111
        const val EHOSTDOWN = 112
        const val EHOSTUNREACH = 113

        /** The errnos the mapping has an arm for, as Linux's `errno-base.h` and `errno.h` number them (x86, arm: the same). */
        val LINUX_ERRNOS: IntArray =
            intArrayOf(
                EPERM,
                EACCES,
                EINVAL,
                EPIPE,
                ENETDOWN,
                ENETUNREACH,
                ECONNABORTED,
                ECONNRESET,
                ETIMEDOUT,
                ECONNREFUSED,
                EHOSTDOWN,
                EHOSTUNREACH,
                ENFILE,
                EMFILE,
                EADDRINUSE,
                EADDRNOTAVAIL,
                ENOTCONN,
            )

        /** Built once, on the first mapped exception that needs it: not on a hot path. */
        val current: JdkErrnoTable by lazy { buildHostErrnoTable() }
    }
}

/** This process's table: built from the natives on a Linux JVM, [JdkErrnoTable.NotLocalized] everywhere else. */
internal expect fun buildHostErrnoTable(): JdkErrnoTable
