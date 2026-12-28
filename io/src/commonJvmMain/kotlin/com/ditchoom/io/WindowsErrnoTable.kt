package com.ditchoom.io

/**
 * The Winsock half of a [JdkErrnoTable] for Windows, shared by every JVM module that reads a JDK socket exception ([JdkErrnoTable]'s
 * readers: `:tcp`, `:quic-quiche`). The words come from the caller ([build]'s `messageOf`): on JDK 21+ each module's `java.lang.foreign` tier
 * asks kernel32 `FormatMessageW(FROM_SYSTEM | IGNORE_INSERTS, language 0)`, the call the JDK makes for its socket messages (OpenJDK
 * `jni_util_md.c getLastErrorString`), so the language is the JDK's. What is decided here, once: which Winsock errors, which Linux errno
 * each means, and the JDK's trimming of the text.
 *
 * The JDK words its connect refusal itself in English (`Connection refused: connect`, seen on Windows 11), so the mapping reads that one as English
 * whatever the table says; the table is for the errors the JDK takes from the system's text (the descriptor limit, resets, unreachable).
 * Likewise `Cannot assign requested address: sendto` (WSAEADDRNOTAVAIL, seen on a GitHub Windows runner) is the JDK's own text, while
 * `FormatMessageW(10049)` says "The requested address is not valid in its context": a pair absent from the table is not a gap when the
 * JDK writes the text itself. Proven on an English Windows only; a real non-English Windows has not been tried (the lookup takes whatever words the table is given, and
 * `WindowsErrnoTableTests` feeds it German ones).
 */
@InternalIoApi
object WindowsErrnoTable {
    /**
     * The table of [messageOf] (a Winsock error's `FormatMessageW` text, null when the system gave none), or [JdkErrnoTable.Unavailable]
     * naming the first error it gave none for.
     */
    fun build(messageOf: (winsock: Int) -> String?): JdkErrnoTable {
        val texts = ArrayList<String>(WINSOCK.size)
        val errnos = ArrayList<Int>(WINSOCK.size)
        for ((winsock, errno) in WINSOCK) {
            val raw = messageOf(winsock) ?: return JdkErrnoTable.Unavailable("FormatMessageW($winsock) wrote no text")
            val text = trimmed(raw)
            if (text.isEmpty()) return JdkErrnoTable.Unavailable("FormatMessageW($winsock) wrote no text")
            texts.add(text)
            errnos.add(errno)
        }
        return JdkErrnoTable.Built(texts.toTypedArray(), errnos.toIntArray())
    }

    /** The JDK drops the final line break and `.` of the system's text. */
    fun trimmed(text: String): String {
        var end = text.length
        if (end > MIN_TRIMMED) {
            if (text[end - 1] == '\n') end--
            if (text[end - 1] == '\r') end--
            if (text[end - 1] == '.') end--
        }
        return text.substring(0, end)
    }

    private const val MIN_TRIMMED = 3

    /** The Winsock error (`WSAE*`) and the Linux errno of [JdkErrnoTable] it means. EPERM, EPIPE, ENFILE and ENOMEM have no Winsock error. */
    private val WINSOCK: List<Pair<Int, Int>> =
        listOf(
            10013 to JdkErrnoTable.EACCES, // WSAEACCES
            10022 to JdkErrnoTable.EINVAL, // WSAEINVAL
            10024 to JdkErrnoTable.EMFILE, // WSAEMFILE
            10048 to JdkErrnoTable.EADDRINUSE, // WSAEADDRINUSE
            10049 to JdkErrnoTable.EADDRNOTAVAIL, // WSAEADDRNOTAVAIL
            10050 to JdkErrnoTable.ENETDOWN, // WSAENETDOWN
            10051 to JdkErrnoTable.ENETUNREACH, // WSAENETUNREACH
            10052 to JdkErrnoTable.ETIMEDOUT, // WSAENETRESET: of a stream, its keep-alive found the peer gone, which Linux says so
            10053 to JdkErrnoTable.ECONNABORTED, // WSAECONNABORTED
            10054 to JdkErrnoTable.ECONNRESET, // WSAECONNRESET
            10055 to JdkErrnoTable.ENOBUFS, // WSAENOBUFS
            10057 to JdkErrnoTable.ENOTCONN, // WSAENOTCONN
            10060 to JdkErrnoTable.ETIMEDOUT, // WSAETIMEDOUT
            10061 to JdkErrnoTable.ECONNREFUSED, // WSAECONNREFUSED
            10064 to JdkErrnoTable.EHOSTDOWN, // WSAEHOSTDOWN
            10065 to JdkErrnoTable.EHOSTUNREACH, // WSAEHOSTUNREACH
        )
}
