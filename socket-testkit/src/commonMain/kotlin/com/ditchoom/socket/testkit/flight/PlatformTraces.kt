package com.ditchoom.socket.testkit.flight

/** What a file on disk looked like when it was looked at. */
internal sealed interface FileStamp {
    data object Missing : FileStamp

    data class Present(
        val modifiedMillis: Long,
        val size: Long,
    ) : FileStamp
}

/**
 * The platform trace files (the qlog directory's files, the TLS key log) that existed, each with its [FileStamp].
 * Taken when a test begins and again when it fails: what differs is what the test wrote. No wall clock is compared,
 * because a file's modified time comes from the kernel's coarse clock, which can read earlier than the test's start.
 */
internal class PlatformTraces(
    private val stamps: Map<String, FileStamp.Present>,
) {
    /** The paths that are new or whose stamp differs from [before], sorted. */
    fun changedSince(before: PlatformTraces): List<String> = stamps.filter { (path, stamp) -> before.stamps[path] != stamp }.keys.sorted()

    companion object {
        val None = PlatformTraces(emptyMap())
    }
}

/** The qlog files and TLS key log that exist now: the per-connection traces a lane switched on. */
internal expect fun platformTraces(): PlatformTraces
