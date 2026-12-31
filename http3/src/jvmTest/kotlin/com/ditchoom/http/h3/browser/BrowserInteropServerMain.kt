@file:JvmName("BrowserInteropServerMain")
@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.browser

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.tracedTo
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.Arrival
import com.ditchoom.io.ByteIn
import com.ditchoom.io.SendStream
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportOffer
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportServerSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.interop.InteropAsk
import com.ditchoom.webtransport.interop.heard
import com.ditchoom.webtransport.interop.writePattern
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * The server a real browser's page dials: [bindHttp3] with WebTransport on loopback, with a certificate minted at each start, so the browser
 * judges what [PeerCertificateSupport.Available.mint] makes against the W3C rules for `serverCertificateHashes`. It does what the session's path
 * asks ([InteropAsk]).
 *
 * `webtransport/scripts/browser-interop.sh` starts it with one argument, a directory. It writes `config.properties` there once it serves (the URL
 * and the certificate's hash) and one `server-NNNN.trace` for each connection, and says every session and its end on stdout. It serves until it is killed.
 */
fun main(args: Array<String>) {
    val directory = File(args.single()).apply { mkdirs() }
    val certificates =
        when (val support = Quiche.peerCertificates) {
            is PeerCertificateSupport.Available -> support
            PeerCertificateSupport.Unavailable -> error("this JVM cannot mint a certificate for a browser")
        }
    recordedBlocking {
        certificates.mint().use { certificate ->
            val pages = Pages()
            bindHttp3(
                Quiche,
                certificate = certificate,
                at = BindTo.loopback(LocalPort.Ephemeral),
                quicOptions = tracedTo(directory),
                options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                onWebTransport = { pages.answer(it) },
                onRequest = { respond(h3Head(Status.NotFound)) },
            ) {
                println("certificate valid ${certificate.notBefore}..${certificate.notAfter}")
                announce(directory, "https://127.0.0.1:${port.number}", certificate.hash)
                awaitCancellation()
            }.getOrElse { error("the browser interop server is not serving: $it") }
        }
    }
}

/** Writes the configuration whole or not at all: its presence is what the script waits for. */
private fun announce(
    directory: File,
    url: String,
    hash: CertificateHash,
) {
    val bytes = hash.value
    val hex = (bytes.position() until bytes.limit()).joinToString("") { "%02x".format(bytes[it]) }
    val written = directory.resolve("config.properties.part").apply { writeText("url=$url\ncertSha256=$hex\n") }
    Files.move(written.toPath(), directory.resolve("config.properties").toPath(), StandardCopyOption.ATOMIC_MOVE)
    println("serving $url")
}

/** Answers the pages' sessions, and keeps what came of those that gave a name for the [InteropAsk.Told] that asks for it. */
private class Pages {
    private val takes = ConcurrentHashMap<String, CompletableDeferred<String>>()

    private fun take(name: String) = takes.computeIfAbsent(name) { CompletableDeferred() }

    suspend fun answer(offer: WebTransportOffer) {
        println("session ${offer.path} from ${offer.origin}")
        when (val ask = InteropAsk.of(offer.path)) {
            InteropAsk.Echo -> offer.serve { echo() }
            InteropAsk.Reset -> offer.serve { acceptEach { it.confirmedStream().resetOnceRead() }.let { } }
            is InteropAsk.Take -> offer.serve { take(ask.name).complete(hearAll()).let { } }
            is InteropAsk.TakeOne ->
                offer.serve {
                    acceptUniEach {
                        take(
                            ask.name,
                        ).complete(hearOne(it.confirmedStream())).let { }
                    }.let { }
                }
            is InteropAsk.Pour ->
                offer.serve {
                    take(ask.name).complete(pour()).let { }
                    awaitEnd().let { }
                }
            is InteropAsk.Told ->
                offer.serve {
                    openedUni().say(take(ask.name).await())
                    awaitEnd().let { }
                }
            is InteropAsk.Give ->
                offer.serve {
                    give(ask.bytes)
                    awaitEnd().let { }
                }
            is InteropAsk.GiveAndClose ->
                offer.serve {
                    give(ask.bytes)
                    close(WebTransportAppErrorCode(InteropAsk.CLOSE_CODE), InteropAsk.CLOSE_REASON).let { }
                }
            InteropAsk.Refuse, InteropAsk.Unknown ->
                offer.refuse(Status.Forbidden).fold({ }, { println("session ${offer.path} could not be refused: $it") })
        }
    }

    private suspend fun WebTransportOffer.serve(block: suspend WebTransportServerSession.() -> Unit) {
        accept { block() }.fold({ println("session $path is over") }, { println("session $path was not accepted: $it") })
    }

    private suspend fun WebTransportServerSession.echo() {
        coroutineScope {
            launch {
                acceptEach {
                    val stream = it.confirmedStream()
                    stream.say("echo:${stream.text()}")
                }.let { }
            }
            launch { acceptUniEach { openedUni().say("echo:${it.confirmedStream().text()}") }.let { } }
            launch { datagrams.receiveEach { datagrams.send(it.payload.readString().toReadBuffer()).let { } }.let { } }
        }
        println("echo session ended: ${awaitEnd()}")
    }

    /** What came on every unidirectional stream of the session, and how the session ended, a line each. */
    private suspend fun WebTransportServerSession.hearAll(): String {
        val streams = ConcurrentHashMap.newKeySet<String>()
        acceptUniEach { streams.add(it.confirmedStream().heard()) }.let { }
        return (streams.sorted() + "${awaitEnd()}").joinToString("\n").also { println("heard: $it") }
    }

    /** What came on [stream]; the page is told once the first bytes are here. */
    private suspend fun WebTransportServerSession.hearOne(stream: ByteIn): String =
        coroutineScope {
            val begun = CompletableDeferred<Unit>()
            val telling =
                launch {
                    begun.await()
                    openedUni().say(InteropAsk.READING)
                }
            stream.heard { begun.complete(Unit).let { } }.also { if (!begun.isCompleted) telling.cancel() }
        }

    /** How the writes ended. */
    private suspend fun WebTransportServerSession.pour(): String {
        val stream = openedUni()
        while (true) stream.write { writeInt(0) }.fold({ }, { return "$it" })
    }

    private suspend fun WebTransportServerSession.give(bytes: Int) {
        val stream = openedUni()
        stream.writePattern(bytes)
        stream.closeWrite().fold({ }, { error("the finish failed: $it") })
    }

    private suspend fun WebTransportStream.resetOnceRead() {
        read { skip() }.fold({ }, { println("nothing to read before the reset: $it") })
        reset(WebTransportAppErrorCode(InteropAsk.RESET_CODE))
        stop(WebTransportAppErrorCode(InteropAsk.RESET_CODE))
    }
}

private suspend fun WebTransportServerSession.openedUni(): WebTransportSendStream =
    when (val opened = openUni()) {
        is StreamOpen.Opened -> opened.stream
        is StreamNotOpened -> error("no stream: $opened")
    }

/** Writes [text] and finishes. */
private suspend fun SendStream.say(text: String) {
    write { writeText(text) }.fold({ }, { error("the write failed: $it") })
    closeWrite().fold({ }, { error("the finish failed: $it") })
}

/** Everything to the peer's finish, as text. */
private suspend fun ByteIn.text(): String {
    val all = StringBuilder()
    val end = readEach { all.append(readString()) }
    check(end === End.PeerFinished) { "the stream ended after \"$all\" with $end" }
    return all.toString()
}

/** A session exists only after its request was answered, so none of its streams is early data. */
private fun <S> Arrival<S>.confirmedStream(): S =
    when (this) {
        is Arrival.Confirmed -> stream
        is Arrival.Early -> error("a session's stream came as early data")
    }
