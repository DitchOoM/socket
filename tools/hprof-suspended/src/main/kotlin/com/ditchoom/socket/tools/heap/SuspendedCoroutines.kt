package com.ditchoom.socket.tools.heap

import java.io.File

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
): List<Analyzed> = TODO()
