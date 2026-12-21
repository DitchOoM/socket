package com.ditchoom.testkit.flight

import kotlin.io.encoding.Base64

/**
 * Where a platform has no files (a browser), a bundle file is printed to the test log as one line the CI evidence reader finds:
 * `::core-flight-file::<path>::<base64 of the file>::end::`. One line, so a log that wraps or quotes each line (Karma's `LOG: '...'`)
 * does not break it. `scripts/ci-red` extracts the lines from a job's log and writes the files back.
 */
internal const val FLIGHT_MARKER_BEGIN: String = "::core-flight-file::"
internal const val FLIGHT_MARKER_END: String = "::end::"

/** A file longer than this is cut: the marker line stays a line a log keeps whole. */
private const val MARKER_LIMIT_BYTES = 768 * 1024

internal fun flightMarkerLine(
    path: String,
    bytes: ByteArray,
): String {
    val kept = if (bytes.size > MARKER_LIMIT_BYTES) bytes.copyOf(MARKER_LIMIT_BYTES) else bytes
    return FLIGHT_MARKER_BEGIN + path + "::" + Base64.encode(kept) + FLIGHT_MARKER_END
}
