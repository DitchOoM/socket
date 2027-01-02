@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Origin
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.testkit.app.AppFileRefused
import com.ditchoom.testkit.app.AppPeer
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.FileProblem
import com.ditchoom.testkit.app.PeerScrub
import com.ditchoom.testkit.app.loseAfterDelivery
import com.ditchoom.testkit.app.resetAfterDelivery
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.launch

/** What a call the app makes more often than the recording holds it is answered with. */
@ExperimentalHttpApi
sealed interface Repeats {
    /** One more than recorded fails the test: the app made a call the recording does not hold. The default. */
    data object Recorded : Repeats

    /** The last recorded answer again, for an app that polls. */
    data object LastAnswer : Repeats
}

/** In which order the app may make its calls. */
@ExperimentalHttpApi
internal sealed interface CallOrder {
    /** Any order: each call is matched to its own recorded one. The default. */
    data object Free : CallOrder

    /** The order of the recording: a call that skips ahead of an earlier one not yet made does not fit. */
    data object AsRecorded : CallOrder
}

/** How a peer ends the answers it serves. */
@ExperimentalHttpApi
sealed interface AnswerEnds {
    /** Each answer ends as it was recorded: a whole answer is finished, one a loss cut is cut where it was, by the same loss. The default. */
    data object AsRecorded : AnswerEnds

    /**
     * Every answer is cut after its first [pieces] body pieces (as many as it has, at most) by a loss of [why]: the app reads the head, that much
     * of the body, then the loss. A test runs once for each [pieces] from 0 to the pieces the recording holds, to cut at every body piece.
     */
    @Value
    class CutAfter(
        val pieces: Int,
        val why: LossKind,
    ) : AnswerEnds
}

/** What a connection of the file that does not say where it went is served as. */
@ExperimentalHttpApi
internal sealed interface Unnamed {
    /** Refused by name: the file must say where. The default. */
    data object Refuse : Unnamed

    /** Served as [host] on [port]. */
    class At(
        val host: String,
        val port: Int,
    ) : Unnamed
}

/** Which exchanges a peer serves: those of its file, or (a scrub's second run) the ones it is given. */
@ExperimentalHttpApi
internal sealed interface Served {
    /** The file's own, decoded when the peer starts. The default. */
    data object FromFile : Served

    /** These, whatever the file says: the file only names the connections. */
    class These(
        val exchanges: List<HttpExchange>,
    ) : Served
}

/**
 * The recorded other side of an app's HTTP calls, for `appReplayTest`: what the app's calls were answered when the file was recorded
 * (HTTP/1.1 or HTTP/2), served again to the app's own client on the test's network, on virtual time. The answers are matched to the
 * requests, not played as a tape, so the app may call in another order or in parallel; each answer takes as long as it did, so parallel
 * calls finish in a realistic order.
 *
 * - A call is the recorded one when its method, host, path, query and body are the same ([withIgnoredQuery] and [withIgnoredJson] leave
 *   out what changes every run). Headers only choose between calls that are otherwise equal.
 * - A call that is not in the recording fails the test at once, with the closest recorded call, even when the app catches the error.
 * - The same call again is answered in recorded order; one more than recorded fails ([withRepeats] for an app that polls).
 * - A recorded call never made is listed in `AppReplay.calls`, and `AppReplay.assertAllCallsMade()` insists on it.
 *
 * ```kotlin
 * import com.ditchoom.sansio.testkit.RecordingSource
 *
 * fun buyingShowsTheNewOrder(recording: RecordingSource): TestResult =
 *     appReplayTest(recording, HttpPeer.Default.withIgnoredJson("requestId")) {
 *         val http = httpClient(ConnectionScope(backgroundScope, config))
 *         println(http.get("https://api.shop.example/orders", Bodies.Text))
 *         assertAllCallsMade()
 *     }
 * ```
 */
@ExperimentalHttpApi
class HttpPeer private constructor(
    private val ignoredQuery: Set<String>,
    private val ignoredJson: Set<String>,
    private val repeats: Repeats,
    private val order: CallOrder,
    private val unnamed: Unnamed,
    private val served: Served = Served.FromFile,
    private val ends: AnswerEnds = AnswerEnds.AsRecorded,
) : AppPeer {
    /** This peer leaving the query parameters [names] out of what makes two calls the same (a timestamp, a nonce). */
    fun withIgnoredQuery(vararg names: String): HttpPeer =
        HttpPeer(ignoredQuery + names, ignoredJson, repeats, order, unnamed, served, ends)

    /** This peer leaving the JSON fields [names] out of the comparison of bodies, at any depth (a request id, a sent-at time). */
    fun withIgnoredJson(vararg names: String): HttpPeer = HttpPeer(ignoredQuery, ignoredJson + names, repeats, order, unnamed, served, ends)

    /** This peer answering a call made more often than recorded as [repeats] says. */
    fun withRepeats(repeats: Repeats): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, order, unnamed, served, ends)

    /** This peer insisting on the order of the recording: a call that skips an earlier one not yet made fails the test. */
    fun withRecordedOrder(): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, CallOrder.AsRecorded, unnamed, served, ends)

    /**
     * This peer ending its answers as [ends] says: as recorded (a recorded loss cuts the answer where it was cut), or every answer cut
     * after some of its body pieces by a loss, the way a test of the app's bad-network path asks.
     */
    fun withAnswerEnds(ends: AnswerEnds): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, order, unnamed, served, ends)

    /** This peer cutting every answer after [pieces] of its body pieces (0: after the head) with a loss of [why]. */
    fun withAnswersCutAfter(
        pieces: Int,
        why: LossKind = LossKind.NetworkGone,
    ): HttpPeer = withAnswerEnds(AnswerEnds.CutAfter(pieces, why))

    /** This peer serving a connection whose file does not say where it went as [host] on [port]. */
    fun withOrigin(
        host: String,
        port: Int,
    ): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, order, Unnamed.At(host, port), served)

    override fun plays(protocol: String): Boolean =
        protocol == Http1Protocol(BufferFactory.managed()).name || protocol == Http2Protocol(BufferFactory.managed()).name

    @OptIn(ExperimentalSansIoApi::class)
    override fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    ) {
        val memory = BufferFactory.managed()
        val all =
            when (val s = served) {
                Served.FromFile -> HttpExchanges.of(file, memory).all
                is Served.These -> s.exchanges
            }
        val matching = HttpMatching(ignoredQuery, ignoredJson)
        val byAuthority = all.groupBy { named(it.request.authority) }
        for ((authority, exchanges) in byAuthority) {
            val answers = ReplayAnswers(ExchangePool(authority, exchanges, matching, repeats, order, run), run, ends)
            val on = ServingOn(run.config, run.backgroundScope) { connection, how -> run.cut(connection, how) }
            val host = authority.substringBeforeLast(':')
            val port = authority.substringAfterLast(':').toInt()
            run.net.host(host) {
                launch {
                    val _ =
                        run.net.bindTcp(BindTo.anyAddress(Port(port)), ServerTls.Plaintext, config = run.config) {
                            serve { HttpServing(answers, on, memory, this).serve() }
                        }
                }
            }
        }
    }

    internal fun serving(exchanges: List<HttpExchange>): HttpPeer =
        HttpPeer(ignoredQuery, ignoredJson, repeats, order, unnamed, Served.These(exchanges), ends)

    /** [authority] as `host:port`: the file's own, or the one this peer was told for a connection the file does not place. */
    internal fun named(authority: String): String =
        when {
            authority.isEmpty() ->
                when (unnamed) {
                    Unnamed.Refuse ->
                        throw AppFileRefused(FileProblem.NoOrigin)
                    is Unnamed.At -> "${unnamed.host}:${unnamed.port}"
                }
            ':' in authority -> authority
            else -> "$authority:80"
        }

    override fun claim(
        sessions: List<Where.Session>,
        dialed: List<String>,
    ): List<RecordedConnection> {
        // `Http` speaks HTTP/1.1 and names its sessions `session#N`; where the app dialled one address, that is where they went.
        val origin = if (dialed.size == 1) Origin.At(dialed[0]) else Origin.Unknown
        return sessions
            .filter { it.name.startsWith("session#") }
            .map { RecordedConnection(it, Http1Protocol(BufferFactory.managed()).name, origin) }
    }

    override suspend fun scrub(
        file: ReadBack.Replayable,
        secrets: Secrets,
        memory: BufferFactory,
    ): PeerScrub = HttpScrub(this, secrets, memory).run(file)

    override fun describe(
        file: ReadBack.Replayable,
        memory: BufferFactory,
    ): List<String> {
        val exchanges =
            try {
                HttpExchanges.of(file, memory).all
            } catch (e: NotAnHttpConnection) {
                return super.describe(file, memory)
            }
        return exchanges.map { e ->
            "  ${e.request.method.padEnd(6)} ${e.request.target}  ${told(e.response)}  ${e.took.inWholeMilliseconds} ms"
        }
    }

    override fun toString(): String = "HttpPeer(ignoredQuery=$ignoredQuery, ignoredJson=$ignoredJson, $repeats, $order)"

    companion object {
        /** Compares method, host, path, query and body; any order; one more call than recorded fails. */
        val Default: HttpPeer = HttpPeer(emptySet(), emptySet(), Repeats.Recorded, CallOrder.Free, Unnamed.Refuse)
    }
}

/** The answer in a report's line: `200  2 B`, and how it was cut when it was. */
private fun told(answer: RecordedAnswer): String =
    when (answer) {
        is NoHttpAnswer -> "no answer (${answer.end})"
        is RecordedHttpResponse -> {
            val body = answer.body
            val size = if (body is HttpBody.Held) body.size else 0
            val cut = if (answer.end is AnswerEnd.Cut) " (cut: ${answer.end})" else ""
            "${answer.status}  ${sizeText(size)}$cut"
        }
    }

private fun sizeText(bytes: Int): String = if (bytes < 1024) "$bytes B" else "${bytes / 1024}.${bytes % 1024 * 10 / 1024} KB"

/** The recorded end of an answer happens to [connection], once what was written on it has arrived. */
private fun AppReplay.cut(
    connection: TcpConnection,
    how: AnswerEnd.Cut,
) {
    when (how) {
        is AnswerEnd.Lost -> loseAfterDelivery(connection, how.why)
        is AnswerEnd.LostForGood -> loseAfterDelivery(connection, how.why)
        AnswerEnd.Reset -> resetAfterDelivery(connection)
        AnswerEnd.Closed -> {
            @Suppress("LAUNCH_WITHOUT_END") // the test is over when this scope is, and ends its network with every connection
            backgroundScope.launch { connection.close(Shutdown.DEFAULT_WITHIN) }
        }
        // The server says nothing more: the app gives up again by itself.
        AnswerEnd.GivenUp -> Unit
    }
}
