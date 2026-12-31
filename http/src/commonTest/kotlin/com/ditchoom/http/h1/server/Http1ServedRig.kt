@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h1.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.Responded
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h1.Http1
import com.ditchoom.http.h1.Http1Observed
import com.ditchoom.http.pipebuf.CountedMemory
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.serving.ServingOptions
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One served HTTP/1.1 connection and the client's end of its link as the test's own hands: text in, text out, on virtual time and one thread.
 */
internal class Http1ServedRig(
    settings: H1ServerSettings = H1ServerSettings.Default,
    readPolicy: Deadline = Deadline.Within(60.seconds),
    onRequest: suspend ServerExchange.() -> Responded,
) {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val config =
        TransportConfig.Default
            .withEndWork(Dispatchers.Unconfined)
            .observe(AllLayers.Debug, recorder)

    /** Where the connection makes what it holds: counted, so that a test sees what did not come back. */
    val memory = CountedMemory()
    private val net =
        VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20, memory).also {
            it.watching =
                config.watch
        }
    val owner = ConnectionScope(CoroutineScope(SupervisorJob()), config)
    val served = CompletableDeferred<Outcome<ServedConnection, Failure>>()
    val link: MachineHarness

    init {
        val options =
            Http1ServedOptions(
                settings,
                ServingOptions(
                    readPolicy,
                    Deadline.UntilClosed,
                    Deadline.Within(60.seconds),
                    Dispatchers.Unconfined,
                ),
            )
        CoroutineScope(Dispatchers.Unconfined).launch { served.complete(owner.serveHttp1(net, options, onRequest)) }
        link = net.open()
    }

    fun say(text: String) = link.feed(text)

    /** What the server wrote since the last call, with [FIN] where it ended its side in order. */
    fun heard(): String {
        val text = StringBuilder()
        for ((at, part) in link.writtenHex().split('|').withIndex()) {
            if (at % 2 == 1) {
                if (part == "Finished") text.append(FIN)
            } else {
                part.chunked(2) { text.append(it.toString().toInt(16).toChar()) }
            }
        }
        return text.toString()
    }

    /** [text], and what the server says to it. */
    fun ask(text: String): String {
        say(text)
        return heard()
    }

    /** Time passes a second at a time, as it does. */
    fun pass(time: Duration) = repeat(time.inWholeSeconds.toInt()) { net.advance(1.seconds.inWholeNanoseconds) }

    fun facts(): List<Http1Observed> =
        recorder
            .recording()
            .of(Http1)
            .map { it.fact }
            .filterIsInstance<Http1Observed>()

    companion object {
        const val FIN = "<FIN>"

        fun get(
            path: String,
            vararg fields: String,
        ): String = "GET $path HTTP/1.1\r\nHost: h\r\n" + fields.joinToString("") { "$it\r\n" } + "\r\n"

        fun post(
            path: String,
            vararg fields: String,
        ): String = "POST $path HTTP/1.1\r\nHost: h\r\n" + fields.joinToString("") { "$it\r\n" } + "\r\n"
    }
}

/** [value] in memory of the test's own. */
internal fun text(value: String): ReadBuffer {
    val buffer = BufferFactory.managed().allocate(value.length.coerceAtLeast(1).bytes)
    buffer.writeText(value)
    buffer.resetForRead()
    return buffer
}

internal fun fieldsOf(vararg fields: Pair<String, String>): FieldList {
    val list = FieldList(BufferFactory.managed())
    for ((name, value) in fields) list.add(FieldName(name), value)
    return list
}
