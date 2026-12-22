@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordingLabel
import com.ditchoom.sansio.testkit.RecordingSource
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Whether [appReplayTest] may use a file whose label says it holds real bytes (passwords, tokens, messages) and was not scrubbed.
 * The default refuses: a raw file is of no use in a repository. Say [Allow] by name where that is meant (a recording made a minute ago).
 */
sealed interface RealBytes {
    /** A file of real bytes is refused ([RealBytesRefused]). */
    data object Refuse : RealBytes

    /** A file of real bytes is played. */
    data object Allow : RealBytes
}

/** The file holds real bytes and the test did not say [RealBytes.Allow]. */
class RealBytesRefused : IllegalStateException() {
    override fun toString(): String = "RealBytesRefused: the file is a recording of real bytes; scrub it, or say RealBytes.Allow by name"
}

/** Why a file cannot be played. */
sealed interface FileProblem {
    /** The file holds facts for reading, not a session to replay. */
    data object FactsOnly : FileProblem

    /** The recording does not say where its connections went: a peer can be told with its own origin setting. */
    data object NoOrigin : FileProblem

    /** The file could not be read: [failure] says how it ended. */
    @Value
    class Unreadable(
        val failure: String,
    ) : FileProblem
}

/** The file could not be played: [problem] says what is wrong with it. */
class AppFileRefused(
    val problem: FileProblem,
) : IllegalStateException() {
    override fun toString(): String =
        "AppFileRefused: " +
            when (problem) {
                FileProblem.FactsOnly -> "a file of facts is for reading and cannot be played"
                FileProblem.NoOrigin -> "the recording does not say where its connections went: name it on the peer (HttpPeer.withOrigin)"
                is FileProblem.Unreadable -> "the file could not be read: ${problem.failure}"
            }
}

/**
 * Runs the app's own code against a recording of a real session: no network, no waiting, on virtual time. The recorded peers
 * ([peers], one per protocol the file holds) answer the app's connections on a [FakeNetwork], and [body] is the app: it builds its
 * clients on [AppReplay.transport], calls them as it does, and asserts what it shows.
 *
 * - A call the recording does not hold fails the test, even when the app catches the error it got ([AppReplayFailed]).
 * - A recorded call the app never makes is only listed ([AppReplay.calls]); [AppReplay.assertAllCallsMade] insists.
 * - A file of real bytes is refused unless [realBytes] says [RealBytes.Allow] by name.
 *
 * Everything runs on the test's virtual clock, so delays the recording holds cost nothing. App code that names `Dispatchers.IO`
 * itself runs in real time: pass a dispatcher in.
 *
 * @throws AppFileRefused when the file cannot be read or is a file of facts.
 * @throws RealBytesRefused for a file of real bytes without [RealBytes.Allow].
 * @throws AppReplayFailed with the problems of the run.
 */
fun appReplayTest(
    file: RecordingSource,
    vararg peers: AppPeer,
    realBytes: RealBytes = RealBytes.Refuse,
    memory: BufferFactory = BufferFactory.managed(),
    body: suspend AppReplay.() -> Unit,
): TestResult = runTest { replayApp(file, *peers, realBytes = realBytes, memory = memory, body = body) }

/**
 * [appReplayTest] on a test scope you already have: for a test that asserts the failure of a replay, or runs several. Same rules.
 */
suspend fun TestScope.replayApp(
    file: RecordingSource,
    vararg peers: AppPeer,
    realBytes: RealBytes = RealBytes.Refuse,
    memory: BufferFactory = BufferFactory.managed(),
    body: suspend AppReplay.() -> Unit,
) {
    val bytes = file.bytes()
    val position = bytes.position()
    val read =
        try {
            when (val r = RecordingFile.read(bytes, memory)) {
                is ReadBack.Replayable -> r
                is ReadBack.ForReading -> throw AppFileRefused(FileProblem.FactsOnly)
                is ReadBack.Unreadable -> throw AppFileRefused(FileProblem.Unreadable("${r.failure}"))
            }
        } finally {
            bytes.position(position)
        }
    try {
        if (read.label == RecordingLabel.RealBytes && realBytes == RealBytes.Refuse) throw RealBytesRefused()
        val net = FakeNetwork(this)
        val replay = AppReplay(this, net, read.began)
        val noPeer = ArrayList<AppProblem>()
        for (i in 0 until read.connections.size) {
            val c = read.connections[i]
            if (peers.none { it.plays(c.protocol) }) {
                noPeer +=
                    AppProblem.NoPeer(c.protocol, addressText(c.origin))
            }
        }
        if (noPeer.isNotEmpty()) throw AppReplayFailed(noPeer)
        for (peer in peers) peer.start(read, replay)
        var ended: BodyEnd = BodyEnd.Done
        val job =
            launch {
                try {
                    replay.body()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    ended = BodyEnd.Threw(e)
                }
            }
        replay.runs(job)
        job.join()
        // The app's scope ends with its body: what it opened ends gracefully, on this scheduler, and gives its buffers back.
        replay.backgroundScope.cancel()
        letTheAppEnd(replay.ending)
        val unknown = replay.ledger.problems()
        val threw = ended
        if (unknown.isNotEmpty()) {
            throw AppReplayFailed(
                unknown + if (threw is BodyEnd.Threw) listOf(AppProblem.AppThrew(threw.error.toString())) else emptyList(),
            )
        }
        if (threw is BodyEnd.Threw) throw threw.error
    } finally {
        read.release()
    }
}

private sealed interface BodyEnd {
    object Done : BodyEnd

    class Threw(
        val error: Throwable,
    ) : BodyEnd
}

private fun addressText(origin: Origin): String =
    when (origin) {
        is Origin.At -> origin.address
        else -> "an unknown address"
    }
