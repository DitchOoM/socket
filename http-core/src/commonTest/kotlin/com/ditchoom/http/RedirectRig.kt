package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.test.assertEquals
import kotlin.test.fail

internal fun fields(vararg pairs: Pair<String, String>): FieldList {
    val list = FieldList(BufferFactory.Default)
    for ((name, value) in pairs) list.add(FieldName(name), value)
    return list
}

internal fun Fields.names(): List<String> = (0 until size).map { name(it).text.lowercase() }

internal fun Fields.valueOf(name: String): String? {
    for (i in 0 until size) if (name(i).text.equals(name, ignoreCase = true)) return valueText(i)
    return null
}

/** What the server of one URL answers a request for it: a scripted response head, or never (the test cancels). */
internal sealed interface Script {
    class Answer(
        val status: Int,
        val version: HttpVersion = HttpVersion.Http11,
        val fields: List<Pair<String, String>> = emptyList(),
        val contentBytes: Long = 0,
    ) : Script

    object Hang : Script

    class Fail(
        val failure: End,
    ) : Script
}

internal fun redirect(
    status: Int,
    location: String,
    version: HttpVersion = HttpVersion.Http11,
    contentBytes: Long = 0,
): Script.Answer = Script.Answer(status, version, listOf("Location" to location), contentBytes)

internal fun ok(version: HttpVersion = HttpVersion.Http11): Script.Answer = Script.Answer(200, version)

/** A reply that counts how often it was closed and what it was asked to discard. */
internal class FakeReply(
    override val head: ResponseHead,
    private val list: FieldList,
    val contentBytes: Long,
    val owner: Rig,
) : RedirectReplyBase() {
    /** How often the response itself was released: the base class gives it once however often [close] is called. */
    var releases = 0
        private set
    var discarded: ByteCount? = null
        private set

    override suspend fun discardContent(bound: ByteCount) {
        discarded = bound
    }

    override fun releaseResponse() {
        releases++
        list.release()
    }
}

/** One recorded request: what a hop was sent, with the fields as text because the follower releases them. */
internal class Sent(
    val method: Method,
    val url: Url,
    val fieldsSeen: List<Pair<String, String>>,
    val content: RedirectContent,
    val hopVersion: HttpVersion,
) {
    override fun toString(): String = "$method $url ${fieldsSeen.map { it.first }}"
}

/** Scripted servers by URL; every request and every reply is recorded. */
internal class Rig(
    private val scripts: MutableMap<String, ArrayDeque<Script>> = mutableMapOf(),
) {
    val sent = ArrayList<Sent>()
    val replies = ArrayList<FakeReply>()
    val dialed = ArrayList<Origin>()
    private var dialFails: Origin? = null

    /** What a URL nobody scripted answers, when set. */
    var otherwise: Script? = null
    val versions = HashMap<Origin, HttpVersion>()

    /** The server at [url] (with the method, when given) answers each request with the next script, the last one again. */
    fun on(
        url: String,
        vararg answers: Script,
        method: String = "*",
    ) {
        scripts.getOrPut("$method $url") { ArrayDeque() }.addAll(answers)
    }

    fun refuseDial(origin: Origin) {
        dialFails = origin
    }

    val hops: RedirectHops =
        RedirectHops { origin ->
            dialed.add(origin)
            if (origin == dialFails) {
                Outcome.failed(End.Lost(com.ditchoom.outcome.LossKind.Other))
            } else {
                Outcome.ok(hop(origin))
            }
        }

    private fun hop(origin: Origin): RedirectHop =
        RedirectHop { request ->
            sent.add(
                Sent(
                    request.method,
                    request.url,
                    (0 until request.fields.size).map { request.fields.name(it).text to request.fields.valueText(it) },
                    request.content,
                    versions[origin] ?: HttpVersion.Http11,
                ),
            )
            val key = "${request.method} ${request.url}"
            val queue = scripts[key] ?: scripts["* ${request.url}"]
            val script =
                if (queue ==
                    null
                ) {
                    otherwise ?: fail("no server for $key (hop to $origin)")
                } else if (queue.size >
                    1
                ) {
                    queue.removeFirst()
                } else {
                    queue.first()
                }
            when (script) {
                is Script.Answer -> {
                    val list = FieldList(BufferFactory.Default)
                    for ((n, v) in script.fields) list.add(FieldName(n), v)
                    val reply =
                        FakeReply(ResponseHead(Status(script.status), script.version, list), list, script.contentBytes, this)
                    replies.add(reply)
                    Outcome.ok(reply)
                }
                Script.Hang -> kotlinx.coroutines.awaitCancellation()
                is Script.Fail -> Outcome.failed(script.failure)
            }
        }

    /** Every reply closed exactly once. */
    fun assertAllClosedOnce() {
        for ((i, r) in replies.withIndex()) assertEquals(1, r.releases, "reply #$i (${r.head}) released ${r.releases} times")
    }
}

internal fun get(
    url: String,
    vararg fieldPairs: Pair<String, String>,
): RedirectRequest = RedirectRequest(Method.Get, Url(url), fields(*fieldPairs), RedirectContent.None)

internal fun post(
    url: String,
    content: RedirectContent,
    vararg fieldPairs: Pair<String, String>,
): RedirectRequest = RedirectRequest(Method.Post, Url(url), fields(*fieldPairs), content)

internal fun repeatable(text: String = "payload"): RedirectContent.Again {
    val b = BufferFactory.Default.allocate(text.length.bytes)
    for (c in text) b.writeByte(c.code.toByte())
    b.resetForRead()
    return RedirectContent.Again(b)
}

/** A clock that never waits: a sleep only moves its reading and is recorded in [slept] (nanoseconds). */
internal class RecordingClock : Clock {
    private var at = 0L
    val slept = ArrayList<Long>()

    override fun now(): Nanos = Nanos(at)

    override suspend fun sleepUntil(time: Nanos) {
        slept.add(time.raw - at)
        at = time.raw
    }
}

/** A clock on a test's virtual time: a sleep suspends until the scheduler has advanced that far. */
internal class SchedulerClock(
    private val scheduler: TestCoroutineScheduler,
) : Clock {
    override fun now(): Nanos = Nanos(scheduler.currentTime * 1_000_000)

    override suspend fun sleepUntil(time: Nanos) {
        val left = time.raw - now().raw
        if (left > 0) delay((left + 999_999) / 1_000_000)
    }
}
