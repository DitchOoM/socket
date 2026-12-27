@file:OptIn(
    ExperimentalSansIoApi::class,
    RecordsRealBytes::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.testkit.app

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RealBytesRefusedOnCi
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.RecordingLabel
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.toReadBack
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.flight.filePathOf
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestScope

/**
 * Records an app's real session as a test file: [body] is the app's own code, run once on the real network with the settings its
 * protocols take of the recording ([AppRecording.capture]), and the file it leaves is scrubbed by recording again: the content is
 * decoded by [peers], the [secrets] are replaced (and the credentials every request carries: `authorization`, `cookie`, `x-api-key`…), and
 * the result is what a real client does on a simulated network, saved to [path]. The file starts with the wall-clock time the session
 * began, read on [config]'s clock.
 *
 * **Nothing reaches [path] unless the file is scrubbed.** If a peer cannot search some of its content (a gzip body, an image), or
 * no peer plays what was recorded, the answer is [AppRecorded.Held]: the file of real bytes is kept outside the project ([AppFiles.rawDirectory])
 * and the project is untouched. A recording of real bytes is not made on a CI machine ([AppRecorded.RefusedOnCi]; the app does not run).
 *
 * ```
 * @OptIn(RecordsRealBytes::class)
 * fun main() = runBlocking {
 *     val orders = FilePath.of("src/test/recordings/orders.rec").getOrElse { error("$it") }
 *     println(recordApp(orders, HttpPeer.Default, secrets = Secrets.of(token)) { buyTea() })
 * }
 * ```
 *
 * Several peers record side by side, but a file is scrubbed by one peer: more than one that kept connections holds the recording back
 * ([HeldBack.SeveralPeers]). An exception of [body] is the app's own and passes through, with what was recorded released.
 */
suspend fun recordApp(
    path: FilePath,
    vararg peers: AppPeer,
    secrets: Secrets = Secrets.None,
    config: TransportConfig = TransportConfig.Default,
    files: AppFiles = AppFiles.Disk,
    memory: BufferFactory = BufferFactory.managed(),
    where: RunsWhere = RunsWhere.Detected,
    body: suspend AppRecording.() -> Unit,
): AppRecorded = recordOn(Reach.Os, path, peers.toList(), secrets, config, files, memory, where, {}, body)

/**
 * [recordApp] against a simulated network: the app's sockets are [net]'s (a canned server a test bound on it), and the clocks are its virtual
 * ones, so the time the file says it began is the test's. The same scrub, the same files, the same answer.
 */
suspend fun TestScope.recordAppOn(
    net: FakeNetwork,
    path: FilePath,
    vararg peers: AppPeer,
    secrets: Secrets = Secrets.None,
    files: AppFiles = AppFiles.Disk,
    memory: BufferFactory = BufferFactory.managed(),
    where: RunsWhere = RunsWhere.Detected,
    body: suspend AppRecording.() -> Unit,
): AppRecorded {
    val ending = OwnersEnding()
    return recordOn(
        Reach.Through(net),
        path,
        peers.toList(),
        secrets,
        net.config().endingTold(ending),
        files,
        memory,
        where,
        { letTheAppEnd(ending) },
        body,
    )
}

private suspend fun recordOn(
    reach: Reach,
    path: FilePath,
    peers: List<AppPeer>,
    secrets: Secrets,
    config: TransportConfig,
    files: AppFiles,
    memory: BufferFactory,
    where: RunsWhere,
    afterTheScopeEnds: suspend () -> Unit,
    body: suspend AppRecording.() -> Unit,
): AppRecorded {
    val recorder = Recorder<FromStart>(16.MiB, WhenFull.Stop)
    try {
        // A recording of real bytes is refused on CI: asked before the app runs, by encoding what is recorded so far (nothing).
        recorder.recording().encode(memory, Connections.None, Began.Unknown, RealBytesOnCi.Refuse, where).freeNativeMemory()
    } catch (refused: RealBytesRefusedOnCi) {
        recorder.release()
        return AppRecorded.RefusedOnCi
    }
    val began =
        Began.At(
            config.clocks.wall
                .now()
                .toEpochMilliseconds(),
        )
    var dialed: List<String> = emptyList()
    try {
        coroutineScope {
            val app = AppRecording(this, config, recorder, reach)
            try {
                app.body()
            } finally {
                app.backgroundScope.cancel()
                // The graceful end of what the app opened runs on the test's scheduler: let it, so its buffers are back.
                afterTheScopeEnds()
            }
            dialed = app.dials()
        }
        return AppScrub(path, peers, secrets, files, memory, where).run(recorder.recording(), began, dialed)
    } finally {
        recorder.release()
    }
}

/** What happens to a recording after the app ran: it is claimed, written raw outside the project if it cannot be scrubbed, scrubbed, and saved. */
private class AppScrub(
    private val path: FilePath,
    private val peers: List<AppPeer>,
    private val secrets: Secrets,
    private val files: AppFiles,
    private val memory: BufferFactory,
    private val where: RunsWhere,
) {
    suspend fun run(
        recording: Recording<out Replayable>,
        began: Began,
        dialed: List<String>,
    ): AppRecorded {
        val sessions = LinkedHashSet<String>()
        for (r in recording.all) {
            val f = r.fact
            if (f is ReplayFact) sessions += f.at.name
        }
        if (sessions.isEmpty()) return AppRecorded.Held(HeldBack.NothingRecorded, RawFile.NotKept)
        var unclaimed = sessions.map { Where.Session(it) }
        val claimed = ArrayList<RecordedConnection>()
        val used = ArrayList<AppPeer>()
        for (peer in peers) {
            val got = peer.claim(unclaimed, dialed)
            if (got.isEmpty()) continue
            used += peer
            claimed += got
            val taken = got.map { it.session }.toSet()
            unclaimed = unclaimed.filter { it !in taken }
        }
        // Sessions nobody claims are still written (for you to look at), as a protocol nobody plays.
        for (s in unclaimed) claimed += RecordedConnection(s, "unclaimed", Origin.Unknown)
        val raw = recording.toReadBack(memory, Connections.of(claimed), began, RecordingLabel.RealBytes)
        try {
            if (unclaimed.isNotEmpty()) return held(raw, HeldBack.Unclaimed(unclaimed.map { it.name }))
            if (used.size != 1) return held(raw, HeldBack.SeveralPeers(used.map { it.toString() }))
            return when (val scrubbed = used[0].scrub(raw, secrets, memory)) {
                is PeerScrub.Done -> save(raw, scrubbed)
                is PeerScrub.CouldNotCheck -> held(raw, HeldBack.CouldNotCheck(scrubbed.places))
                is PeerScrub.Unreadable -> held(raw, HeldBack.CannotScrub("the recording could not be decoded: ${scrubbed.failure}"))
                is PeerScrub.Unsupported ->
                    held(
                        raw,
                        HeldBack.CannotScrub("${used[0]} does not scrub ${scrubbed.protocols.joinToString().ifEmpty { "this file" }}"),
                    )
            }
        } finally {
            raw.release()
        }
    }

    private fun save(
        raw: ReadBack.Replayable,
        done: PeerScrub.Done,
    ): AppRecorded {
        try {
            val file = done.file.encode(memory)
            try {
                val written = files.write(path, file)
                if (!written) return held(raw, HeldBack.Unwritable(path))
                val size = file.remaining()
                val report =
                    buildString {
                        append(describe(done.file, peers, memory))
                        for (note in done.notes) append("\n").append(note)
                        if (size > BIG) append("\nthe file is ${size / 1024} KiB: keep photos and video out of a test file")
                        append("\nsaved $path (${done.file.label})")
                    }
                return AppRecorded.Saved(path, report)
            } finally {
                file.freeNativeMemory()
            }
        } finally {
            done.file.release()
        }
    }

    private fun held(
        raw: ReadBack.Replayable,
        why: HeldBack,
    ): AppRecorded {
        val rawPath = filePathOf(files.rawDirectory.text + "/" + path.text.substringAfterLast('/'))
        val bytes = raw.encode(memory, RealBytesOnCi.Refuse, where)
        try {
            return AppRecorded.Held(why, if (files.write(rawPath, bytes)) RawFile.At(rawPath) else RawFile.NotKept)
        } finally {
            bytes.freeNativeMemory()
        }
    }

    private companion object {
        const val BIG = 1024 * 1024
    }
}
