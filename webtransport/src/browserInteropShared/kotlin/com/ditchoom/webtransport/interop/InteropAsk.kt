package com.ditchoom.webtransport.interop

/** What a page asks of the browser interop server, by the path it opens its session at. The server and the page share this file. */
internal sealed interface InteropAsk {
    /** The path of the session that asks for it. */
    val path: String

    /** Every stream and datagram comes back: a bidirectional stream on itself, a unidirectional one on a stream the server opens. */
    data object Echo : InteropAsk {
        override val path: String get() = "/echo"
    }

    /** The server resets and stops each bidirectional stream with [RESET_CODE] once something was read from it. */
    data object Reset : InteropAsk {
        override val path: String get() = "/reset"
    }

    /** The server refuses the session with 403. */
    data object Refuse : InteropAsk {
        override val path: String get() = "/refuse"
    }

    /** The server reads every unidirectional stream to its end and keeps what it heard, the session's end included, under [name]. */
    data class Take(
        val name: String,
    ) : InteropAsk {
        override val path: String get() = "$TAKE$name"
    }

    /**
     * The server reads one unidirectional stream to its end and keeps what it heard under [name] at once, with the session going on. It says
     * [READING] on a stream of its own as soon as it has the first bytes.
     */
    data class TakeOne(
        val name: String,
    ) : InteropAsk {
        override val path: String get() = "$TAKE_ONE$name"
    }

    /** The server writes on one stream until the page stops it, and keeps how its writes ended under [name]. */
    data class Pour(
        val name: String,
    ) : InteropAsk {
        override val path: String get() = "$POUR$name"
    }

    /** The server waits until the session that asked for something under [name] ([Take], [TakeOne], [Pour]) has its answer, sends it on one stream and leaves the close to the page. */
    data class Told(
        val name: String,
    ) : InteropAsk {
        override val path: String get() = "$TOLD$name"
    }

    /** The server writes [bytes] of the pattern on one stream, finishes it and leaves the close to the page. */
    data class Give(
        val bytes: Int,
    ) : InteropAsk {
        override val path: String get() = "$GIVE$bytes"
    }

    /** As [Give], but the server closes the session as soon as its finish is taken, with [CLOSE_CODE] and [CLOSE_REASON]. */
    data class GiveAndClose(
        val bytes: Int,
    ) : InteropAsk {
        override val path: String get() = "$GIVE_AND_CLOSE$bytes"
    }

    /** A path that asks for nothing. */
    data object Unknown : InteropAsk {
        override val path: String get() = "/"
    }

    companion object {
        private const val TAKE = "/take/"
        private const val TAKE_ONE = "/takeone/"
        private const val POUR = "/pour/"
        private const val TOLD = "/told/"
        private const val GIVE = "/give/"
        private const val GIVE_AND_CLOSE = "/giveandclose/"

        /** 0x1e7 is past one of the reserved code points draft section 4.4 skips, so a code that is passed on unmapped does not come back the same. */
        const val RESET_CODE: UInt = 0x1e7u

        /** The top bit is set: a code that went through a signed 32-bit number is not this one. */
        const val CLOSE_CODE: UInt = 0xC0DE0007u

        /** What the server says to [TakeOne] once it reads. */
        const val READING: String = "reading"

        /** Not ASCII: the reason is UTF-8 on the wire. */
        const val CLOSE_REASON: String = "genug für heute"

        fun of(path: String): InteropAsk =
            when {
                path == Echo.path -> Echo
                path == Reset.path -> Reset
                path == Refuse.path -> Refuse
                path.startsWith(TAKE) -> Take(path.removePrefix(TAKE))
                path.startsWith(TAKE_ONE) -> TakeOne(path.removePrefix(TAKE_ONE))
                path.startsWith(POUR) -> Pour(path.removePrefix(POUR))
                path.startsWith(TOLD) -> Told(path.removePrefix(TOLD))
                path.startsWith(GIVE) -> Give(path.removePrefix(GIVE).toInt())
                path.startsWith(GIVE_AND_CLOSE) -> GiveAndClose(path.removePrefix(GIVE_AND_CLOSE).toInt())
                else -> Unknown
            }
    }
}
