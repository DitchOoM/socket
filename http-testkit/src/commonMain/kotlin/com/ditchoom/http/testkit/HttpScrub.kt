@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class)

package com.ditchoom.http.testkit

import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.FieldReserved
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingLabel
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.overwriteIn
import com.ditchoom.sansio.testkit.RecordingSource
import com.ditchoom.sansio.toReadBack
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.app.AppFileRefused
import com.ditchoom.testkit.app.PeerScrub
import com.ditchoom.testkit.app.RealBytes
import com.ditchoom.testkit.app.replayApp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.sansio.Origin as RecordedOrigin

/**
 * Scrubs a recording of HTTP calls by recording again. The calls are decoded (by the protocol's own client, as `appReplayTest` does),
 * the secrets are replaced in every place the kit can read (target, fields, bodies, of the requests and of the answers), and the
 * scrubbed calls are made by a real `Http` client against a peer that serves the scrubbed answers, on a simulated network and
 * virtual time. What that client keeps is the new file: its lengths are right, its checksums are new, and nothing compressed or
 * folded is left over from the old one. A file of HTTP/2 comes out as HTTP/1.1 (the client of the library speaks it): `HttpPeer` plays both.
 *
 * Not found, so not called scrubbed ([PeerScrub.CouldNotCheck]): a body in a coding the kit cannot read (a `content-encoding`, an image,
 * protobuf), and calls to more than one host (a scrub handles one).
 */
@OptIn(
    ExperimentalHttpApi::class,
    ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.http.client.HttpBindingApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)
internal class HttpScrub(
    private val peer: HttpPeer,
    private val secrets: Secrets,
    private val memory: BufferFactory,
) {
    private val credentialCounts = LinkedHashMap<String, Int>()
    private var namedPlaces = 0

    suspend fun run(file: ReadBack.Replayable): PeerScrub {
        val decoded =
            try {
                HttpExchanges.of(file, memory).all
            } catch (e: NotAnHttpConnection) {
                return PeerScrub.Unsupported(
                    file.connections
                        .protocols()
                        .filter { peer.plays(it) }
                        .ifEmpty { listOf(e.protocol) },
                )
            }
        val places = unreadable(decoded)
        if (places.isNotEmpty()) return PeerScrub.CouldNotCheck(places)
        val authorities =
            try {
                decoded.map { peer.named(it.request.authority) }.distinct()
            } catch (e: AppFileRefused) {
                return PeerScrub.Unreadable(
                    "the recording does not say where its connections went: name it on the peer (HttpPeer.withOrigin)",
                )
            }
        if (authorities.size > 1) {
            return PeerScrub.CouldNotCheck(
                listOf("calls to ${authorities.size} hosts (${authorities.joinToString()}): a scrub handles one host"),
            )
        }
        if (authorities.isEmpty()) return PeerScrub.Unreadable("the recording holds no call that reached a connection")
        val authority = authorities[0]
        val scrubbed = decoded.map { scrub(it, authority) }
        return again(file, scrubbed, authority)
    }

    /** The places the kit cannot read: a body in a coding it does not decode. */
    private fun unreadable(exchanges: List<HttpExchange>): List<String> {
        val out = ArrayList<String>()
        for (e in exchanges) {
            val call = e.request.line()
            if (e.request.body is HttpBody.Held) for (c in codings(e.request.fields)) out += "$call request body: $c"
            val answer = e.response
            if (answer is RecordedHttpResponse && answer.body is HttpBody.Held) {
                for (c in codings(answer.fields)) out += "$call response body: $c"
            }
        }
        return out
    }

    /** What in [fields] says the body is not text the kit can search: one line each (none when it is). */
    private fun codings(fields: List<HttpField>): List<String> {
        val out = ArrayList<String>()
        for (f in fields) {
            val name = f.name.lowercase()
            val value = f.value.trim().lowercase()
            if (name == "content-encoding" && value != "identity") out += "content-encoding $value"
            if (name == "content-type" && Opaque.any { value.startsWith(it) }) out += "content-type $value"
        }
        return out
    }

    private fun scrub(
        e: HttpExchange,
        authority: String,
    ): HttpExchange {
        val request = e.request
        val response =
            when (val answer = e.response) {
                is NoHttpAnswer -> answer
                is RecordedHttpResponse ->
                    RecordedHttpResponse(answer.status, fields(answer.fields), body(answer.body), answer.pieces, answer.end)
            }
        return HttpExchange(
            e.number,
            e.at,
            e.took,
            RecordedHttpRequest(authority, request.method, text(request.target), fields(request.fields), body(request.body)),
            response,
        )
    }

    private fun fields(fields: List<HttpField>): List<HttpField> =
        fields.map { f ->
            val lower = f.name.lowercase()
            if (lower in Credentials) {
                credentialCounts[lower] = (credentialCounts[lower] ?: 0) + 1
                HttpField(f.name, "x".repeat(f.value.length))
            } else {
                HttpField(f.name, text(f.value))
            }
        }

    private fun text(value: String): String {
        if (secrets.size == 0 || value.isEmpty()) return value
        val source = memory.allocate((value.length * 3).bytes)
        source.writeText(value)
        source.resetForRead()
        val out = secrets.overwriteIn(source, memory)
        try {
            if (out.changed == 0) return value
            namedPlaces++
            return out.content.readText(out.content.remaining())
        } finally {
            out.content.freeNativeMemory()
            source.freeNativeMemory()
        }
    }

    private fun body(body: HttpBody): HttpBody =
        when (body) {
            HttpBody.Empty -> body
            is HttpBody.Held -> {
                val out = secrets.overwriteIn(body.read(), memory)
                if (out.changed > 0) namedPlaces++
                HttpBody.Held(out.content)
            }
        }

    /** Serves [exchanges] to the app's own client, makes each call as the recording did, and keeps what the client kept. */
    private suspend fun again(
        file: ReadBack.Replayable,
        exchanges: List<HttpExchange>,
        authority: String,
    ): PeerScrub {
        val raw = file.encode(memory, RealBytesOnCi.Allow)
        val recorder = Recorder<FromStart>(16.MiB, WhenFull.Stop)
        val test = TestScope()
        val finished =
            test.async {
                try {
                    test.replayApp(
                        RecordingSource { raw.also { it.position(0) } },
                        peer.serving(exchanges),
                        realBytes = RealBytes.Allow,
                        memory = memory,
                    ) {
                        val host = authority.substringBeforeLast(':')
                        val port = authority.substringAfterLast(':').toInt()
                        val origin = if (port == 443) Origin.Https(host) else Origin.Http(host, Port(port))
                        val owner = ConnectionScope(backgroundScope, config)
                        val http =
                            owner.http(
                                // The replay's peer speaks no TLS: the recording holds the bytes as they were.
                                transport(origin.dial, ClientTls.Plaintext),
                                origin,
                                settings = HttpSettings.Default.withReplay(recorder, SentBytes.Keep),
                            )
                        // Each call is made at its recorded time, so parallel calls stay parallel.
                        val calls =
                            exchanges.map { ex ->
                                launch {
                                    delay(ex.at)
                                    val call =
                                        http.call(Route(Method(ex.request.method), ReplaySafety.Unsafe)) {
                                            path(ex.request.target)
                                            for (f in ex.request.fields) {
                                                if (f.name.startsWith(":") || f.name.lowercase() in Written) continue
                                                try {
                                                    header(FieldName(f.name), f.value)
                                                } catch (reserved: FieldReserved) {
                                                    // The connection writes this field itself.
                                                }
                                            }
                                            val sent = ex.request.body
                                            if (sent is HttpBody.Held) body(Bodies.bytes(contentType(ex.request.fields)), sent.read())
                                        }
                                    // Only that it was read: a buffer answered here would be this run's to free. One the app gave up is
                                    // given up again, when it was.
                                    if (ex.response.end == AnswerEnd.GivenUp) {
                                        val _ = withTimeoutOrNull(ex.took) { call.read(Bodies.Discard) }
                                    } else {
                                        val _ = call.read(Bodies.Discard)
                                    }
                                }
                            }
                        calls.joinAll()
                    }
                    Run.Done
                } catch (e: Throwable) {
                    Run.Failed(e.toString())
                }
            }
        // The run's virtual time is driven here, a second at a time (each event still runs at its own time): no real waiting. A day
        // of it without an end is a run that is stuck.
        var steps = 0
        while (!finished.isCompleted && steps < MAX_STEPS) {
            test.testScheduler.advanceTimeBy(1.seconds)
            test.testScheduler.runCurrent()
            if (!finished.isCompleted) yield()
            steps++
        }
        test.backgroundScope.cancel()
        // Nobody runs this scheduler after here, and what was cancelled still has its connections to end and their memory to give back.
        // What was cancelled is background work, which advanceUntilIdle does not wait for: runCurrent runs it, before and after.
        test.testScheduler.runCurrent()
        test.testScheduler.advanceUntilIdle()
        test.testScheduler.runCurrent()
        raw.freeNativeMemory()
        if (!finished.isCompleted) return PeerScrub.Unreadable("the scrubbed calls did not end within a day of virtual time")
        try {
            when (val ended = finished.await()) {
                Run.Done -> Unit
                is Run.Failed -> return PeerScrub.Unreadable("the scrubbed calls could not be made again: ${ended.what}")
            }
            val recording = recorder.recording()
            val sessions = LinkedHashSet<String>()
            for (r in recording.all) {
                val f = r.fact
                if (f is ReplayFact) sessions += f.at.name
            }
            val connections =
                Connections.of(
                    sessions.map { RecordedConnection(Where.Session(it), Http1Protocol(memory).name, RecordedOrigin.At(authority)) },
                )
            return PeerScrub.Done(recording.toReadBack(memory, connections, file.began, RecordingLabel.Scrubbed), notes())
        } finally {
            recorder.release()
        }
    }

    private fun contentType(fields: List<HttpField>): String =
        fields
            .filter { it.name.equals("content-type", ignoreCase = true) }
            .map { it.value }
            .plus("application/octet-stream")
            .first()

    private fun notes(): List<String> {
        val parts = ArrayList<String>()
        for ((name, count) in credentialCounts) parts += "$name ($count)"
        if (namedPlaces > 0) parts += "$namedPlaces place(s) with a named secret"
        val first = if (parts.isEmpty()) "scrubbed: nothing matched" else "scrubbed: ${parts.joinToString()}"
        val second = if (secrets.size > 0 && namedPlaces == 0) "\nno named secret was found: check the names you gave" else ""
        return listOf(first + second, "look at these yourself: names, e-mail addresses and phone numbers in bodies are not searched")
    }

    private sealed interface Run {
        data object Done : Run

        class Failed(
            val what: String,
        ) : Run
    }

    private companion object {
        const val MAX_STEPS = 24 * 60 * 60

        /** Always replaced, whole: the credentials every request and answer may carry. */
        val Credentials = setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key")

        /** The fields the connection writes itself, from the call. */
        val Written =
            setOf("host", "content-length", "content-type", "connection", "keep-alive", "transfer-encoding", "upgrade", "te", "trailer")

        /** Content types of bodies that are not text: their bytes cannot be searched in a way that means anything. */
        val Opaque =
            listOf(
                "image/",
                "audio/",
                "video/",
                "application/octet-stream",
                "application/x-protobuf",
                "application/protobuf",
                "application/grpc",
                "application/zip",
                "application/gzip",
                "application/pdf",
            )
    }
}
