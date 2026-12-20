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
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ReadBack
import com.ditchoom.testkit.app.AppFileRefused
import com.ditchoom.testkit.app.AppPeer
import com.ditchoom.testkit.app.AppReplay
import com.ditchoom.testkit.app.FileProblem
import com.ditchoom.testkit.net.bindTcp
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
 * ```
 * @Test fun buyingShowsTheNewOrder() = appReplayTest(OrdersFile, HttpPeer.Default.withIgnoredJson("requestId")) { ... }
 * ```
 */
@ExperimentalHttpApi
class HttpPeer private constructor(
    private val ignoredQuery: Set<String>,
    private val ignoredJson: Set<String>,
    private val repeats: Repeats,
    private val order: CallOrder,
    private val unnamed: Unnamed,
) : AppPeer {
    /** This peer leaving the query parameters [names] out of what makes two calls the same (a timestamp, a nonce). */
    fun withIgnoredQuery(vararg names: String): HttpPeer = HttpPeer(ignoredQuery + names, ignoredJson, repeats, order, unnamed)

    /** This peer leaving the JSON fields [names] out of the comparison of bodies, at any depth (a request id, a sent-at time). */
    fun withIgnoredJson(vararg names: String): HttpPeer = HttpPeer(ignoredQuery, ignoredJson + names, repeats, order, unnamed)

    /** This peer answering a call made more often than recorded as [repeats] says. */
    fun withRepeats(repeats: Repeats): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, order, unnamed)

    /** This peer insisting on the order of the recording: a call that skips an earlier one not yet made fails the test. */
    fun withRecordedOrder(): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, CallOrder.AsRecorded, unnamed)

    /** This peer serving a connection whose file does not say where it went as [host] on [port]. */
    fun withOrigin(
        host: String,
        port: Int,
    ): HttpPeer = HttpPeer(ignoredQuery, ignoredJson, repeats, order, Unnamed.At(host, port))

    override fun plays(protocol: String): Boolean =
        protocol == Http1Protocol(BufferFactory.managed()).name || protocol == Http2Protocol(BufferFactory.managed()).name

    @OptIn(ExperimentalSansIoApi::class)
    override fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    ) {
        val memory = BufferFactory.managed()
        val all = HttpExchanges.of(file, memory).all
        val matching = HttpMatching(ignoredQuery, ignoredJson)
        val byAuthority = all.groupBy { named(it.request.authority) }
        for ((authority, exchanges) in byAuthority) {
            val pool = ExchangePool(authority, exchanges, matching, repeats, order, run)
            val host = authority.substringBeforeLast(':')
            val port = authority.substringAfterLast(':').toInt()
            run.net.host(host) {
                launch {
                    val _ =
                        run.net.bindTcp(BindTo.anyAddress(Port(port)), run.config) {
                            serve { HttpServing(pool, run, memory).serve(this) }
                        }
                }
            }
        }
    }

    /** [authority] as `host:port`: the file's own, or the one this peer was told for a connection the file does not place. */
    private fun named(authority: String): String =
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

    override fun toString(): String = "HttpPeer(ignoredQuery=$ignoredQuery, ignoredJson=$ignoredJson, $repeats, $order)"

    companion object {
        /** Compares method, host, path, query and body; any order; one more call than recorded fails. */
        val Default: HttpPeer = HttpPeer(emptySet(), emptySet(), Repeats.Recorded, CallOrder.Free, Unnamed.Refuse)
    }
}
