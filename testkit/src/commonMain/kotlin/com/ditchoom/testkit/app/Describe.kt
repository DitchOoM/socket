@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.testkit.RecordingSource
import kotlin.time.Instant

/** [file] cannot be described: [failure] says how reading it ended, or that it holds facts only. */
class DescribeRefused(
    val failure: String,
) : IllegalStateException() {
    override fun toString(): String = "DescribeRefused: $failure"
}

/**
 * [file] as text a person (and `git diff`) reads: its label, when it began, its connections and, for every connection a peer in [peers] plays,
 * what that peer says of it (`GET /orders?page=1  200  2.1 KB  140 ms`). The bytes of a recording are binary, so a review cannot read them;
 * this is what to show instead (the guide has the one line that makes `git diff` use it).
 *
 * @throws DescribeRefused when [file] cannot be read as a recording.
 */
fun describe(
    file: RecordingSource,
    vararg peers: AppPeer,
    memory: BufferFactory = BufferFactory.managed(),
): String {
    val bytes = file.bytes()
    val position = bytes.position()
    val read =
        try {
            when (val r = RecordingFile.read(bytes, memory)) {
                is ReadBack.Replayable -> r
                is ReadBack.ForReading -> throw DescribeRefused("a file of facts: ${r.lines.size} lines, nothing to play")
                is ReadBack.Unreadable -> throw DescribeRefused("${r.failure}")
            }
        } finally {
            bytes.position(position)
        }
    try {
        return describe(read, peers.toList(), memory)
    } finally {
        read.release()
    }
}

internal fun describe(
    read: ReadBack.Replayable,
    peers: List<AppPeer>,
    memory: BufferFactory,
): String =
    buildString {
        append("socket recording ").append(read.label).append('\n')
        append("began ")
            .append(
                when (val b = read.began) {
                    Began.Unknown -> "at an unknown time"
                    is Began.At -> Instant.fromEpochMilliseconds(b.epochMillis).toString()
                    else -> b.toString()
                },
            ).append('\n')
        append("connections ").append(read.connections.size)
        for (i in 0 until read.connections.size) {
            val c = read.connections[i]
            append("\n  ")
                .append(c.session.name)
                .append("  ")
                .append(c.protocol)
                .append("  ")
                .append(c.origin)
        }
        for (peer in peers) for (line in peer.describe(read, memory)) append("\n").append(line)
    }
