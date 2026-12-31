@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Origin
import com.ditchoom.http.client.HttpOrigin
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.http
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.encode
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import com.ditchoom.sansio.Origin as RecordedOrigin

/** What the canned server of a recording answers one call with, after [wait]. */
class Canned(
    val status: Int = 200,
    val body: String = "",
    val wait: Duration = 0.milliseconds,
    val fields: List<Pair<String, String>> = emptyList(),
    /** When not empty the body comes as these chunks (chunked), [gap] apart, as reads of their own. */
    val chunks: List<String> = emptyList(),
    val gap: Duration = 0.milliseconds,
    /** False: the server goes quiet after the last chunk, so the test's network ends the answer. */
    val finishes: Boolean = true,
)

/** The origin every recording of these tests went to. */
val ShopOrigin: Origin.Http = Origin.Http("api.shop.test", 8080)

/** The file's address of [ShopOrigin]. */
const val SHOP_ADDRESS = "api.shop.test:8080"

/**
 * Records the app's real calls: [calls] runs the app on a [FakeNetwork] whose server answers from [canned] (`"GET /orders?page=1"` keys) after
 * each answer's wait, with the client keeping every input in a recorder; the file it saves names [ShopOrigin] as where the connections went.
 * Everything runs on the test's virtual time.
 */
suspend fun TestScope.recordShop(
    canned: Map<String, Canned>,
    net: FakeNetwork = cannedNetwork(canned),
    calls: suspend (Shop) -> Unit,
): PlatformBuffer {
    val recorder = Recorder(4.MiB, WhenFull.Stop)
    val owner = ConnectionScope(backgroundScope, net.config())
    val http: HttpOrigin =
        owner.http(
            net.transport(ShopOrigin.dial, ClientTls.Plaintext, config = net.config()),
            ShopOrigin,
            settings = HttpSettings.Default.withReplay(recorder, SentBytes.Keep),
        )
    calls(Shop(http))
    val recording = recorder.recording()
    val sessions = LinkedHashSet<String>()
    for (r in recording.all) (r.fact as? ReplayFact)?.let { sessions += it.at.name }
    val connections =
        Connections.of(sessions.map { RecordedConnection(Where.Session(it), "http1-client/1", RecordedOrigin.At(SHOP_ADDRESS)) })
    val file = recording.encode(BufferFactory.managed(), connections, Began.At(1_700_000_000_000), RealBytesOnCi.Allow)
    recorder.release()
    return file
}

/** A [FakeNetwork] with the shop's host on it, whose server answers from [canned] (`"GET /orders?page=1"` keys) after each answer's wait. */
fun TestScope.cannedNetwork(canned: Map<String, Canned>): FakeNetwork {
    val net = FakeNetwork(this)
    net.host(ShopOrigin.host.toString()) {
        launch {
            val _ =
                net.bindTcp(BindTo.anyAddress(Port(ShopOrigin.port.number)), ServerTls.Plaintext, config = net.config()) {
                    serve { cannedServer(canned) }
                }
        }
    }
    return net
}

private suspend fun com.ditchoom.tcp.TcpConnection.cannedServer(canned: Map<String, Canned>) {
    var partial = ""
    readEach {
        val got = readString()
        partial += got
        while (true) {
            val headEnd = partial.indexOf("\r\n\r\n")
            if (headEnd < 0) break
            val head = partial.substring(0, headEnd)
            val length =
                Regex("content-length: *(\\d+)", RegexOption.IGNORE_CASE)
                    .find(head)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt() ?: 0
            if (partial.length < headEnd + 4 + length) break
            partial = partial.substring(headEnd + 4 + length)
            val requestLine = head.substringBefore("\r\n").split(' ')
            val answer = canned["${requestLine[0]} ${requestLine[1]}"] ?: Canned(404)
            delay(answer.wait)
            if (answer.chunks.isNotEmpty()) {
                val first =
                    "HTTP/1.1 ${answer.status} X\r\ntransfer-encoding: chunked\r\n" +
                        answer.fields.joinToString("") { "${it.first}: ${it.second}\r\n" } + "\r\n"
                writeText(first)
                for (chunk in answer.chunks) {
                    delay(answer.gap)
                    writeText("${chunk.length.toString(16)}\r\n$chunk\r\n")
                }
                if (answer.finishes) writeText("0\r\n\r\n") else awaitCancellation()
                continue
            }
            val text =
                "HTTP/1.1 ${answer.status} X\r\ncontent-length: ${answer.body.length}\r\n" +
                    answer.fields.joinToString("") { "${it.first}: ${it.second}\r\n" } + "\r\n" + answer.body
            writeText(text)
        }
    }
}

private suspend fun com.ditchoom.tcp.TcpConnection.writeText(text: String) {
    val out = BufferFactory.managed().allocate(maxOf(1, text.length).bytes)
    out.writeText(text)
    out.resetForRead()
    write(out)
}
