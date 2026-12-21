package com.ditchoom.transport

import com.ditchoom.outcome.Value

/**
 * The raw code a platform reported, kept as data and never as text, on the failures that name no leaf for it
 * ([IoFault.Unmapped], [IoFault.CallRejected]). Each platform's own number space is its own case, so a code is never read under another's.
 */
sealed interface PlatformCode {
    /** A POSIX errno [number], in the numbering of the host that raised it (Linux, Darwin and Winsock differ). */
    @Value
    class Errno(
        val number: Int,
    ) : PlatformCode {
        override fun toString(): String = "errno $number"
    }

    /** A Network.framework error: its [domain] (1 posix, 2 dns, 3 tls, 4 wifi aware) and [code] within it. */
    @Value
    class Nw(
        val domain: Int,
        val code: Int,
    ) : PlatformCode {
        override fun toString(): String = "NWError domain $domain code $code"
    }

    /** A Node.js error `code` (`ECONNREFUSED`, `ERR_SOCKET_CLOSED`, `UNKNOWN`...). */
    @Value
    class Node(
        val code: String,
    ) : PlatformCode {
        override fun toString(): String = "Node $code"
    }

    /** A JDK exception of [className] that the JDK gives no code for: its words travel as the failure's `PlatformDetail`. */
    @Value
    class Jdk(
        val className: String,
    ) : PlatformCode {
        override fun toString(): String = "JDK $className"
    }
}
