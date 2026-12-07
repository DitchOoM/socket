package com.ditchoom.socket.nio.seat

/**
 * Whether a contended link's free-link writer waits one dispatcher turn so the writers in that turn leave in its
 * `writev` ([Turn]), or writes at once ([Immediate]). Decided once per OS, like [JvmTcpTransport.defaultFor];
 * `-Dsocket.jvm.tcp.coalesce=turn|immediate` overrides it (benchmarks).
 */
internal sealed interface WriteCoalescing {
    /** Waits one turn on a contended link. */
    data object Turn : WriteCoalescing

    /** Writes at once: the pre-coalescing path. */
    data object Immediate : WriteCoalescing

    companion object {
        const val PROPERTY = "socket.jvm.tcp.coalesce"

        /**
         * The default on [osName] (`os.name`). [Turn] on Windows (TcpBurst 4.76x: each Winsock send is dear, so packing
         * wins) and macOS (1.12x). [Immediate] on Linux, which Android reports (the turn lost 8-9% there), and on any
         * OS not named here.
         */
        fun defaultFor(osName: String): WriteCoalescing =
            when {
                osName.startsWith("Windows", ignoreCase = true) -> Turn
                osName.startsWith("Mac OS", ignoreCase = true) -> Turn
                else -> Immediate
            }

        /** The property's value as a mode; an unknown value fails loudly rather than pick one silently. */
        fun named(value: String): WriteCoalescing =
            when (value) {
                "turn" -> Turn
                "immediate" -> Immediate
                else -> throw IllegalArgumentException("-D$PROPERTY takes turn or immediate, got '$value'")
            }

        val platformDefault: WriteCoalescing by lazy(LazyThreadSafetyMode.PUBLICATION) {
            System.getProperty(PROPERTY)?.let(::named) ?: defaultFor(System.getProperty("os.name").orEmpty())
        }
    }
}
