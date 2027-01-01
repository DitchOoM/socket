package com.ditchoom.http.h1

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.testkit.ContractSuite
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.Failures

/** Options small enough that an oversized head is cheap to build, large enough for every transcript here. */
private val serverContractOptions: HttpServerOptions =
    HttpServerOptions.Default.withLimits(ServerLimits.Default.withHead(HeadLimits.Default.withMaxHeadBytes(256.bytes)))

private fun answeringServer(log: EventLog): Machine {
    val requests = LoggedRequests(log, answerWith("ok"))
    val server = H1Server(H1ServerSettings.Default, serverContractOptions, testMemory, requests)
    requests.server = server
    return LoggedServer(server, log)
}

private val get = "GET /wiki HTTP/1.1\r\nHost: example.org\r\nAccept: */*\r\n\r\n"
private val chunkedPost =
    "POST /up HTTP/1.1\r\nHost: example.org\r\nTransfer-Encoding: chunked\r\n\r\n4;x=\"1\"\r\nWiki\r\n5\r\npedia\r\n0\r\nX-Sum: 9\r\n\r\n"
private val lengthPost = "PUT /items/7 HTTP/1.1\r\nHost: example.org\r\nContent-Length: 11\r\n\r\n{\"id\":\"7\"}\n"

/** A request head past [serverContractOptions]' 256 bytes, with no empty line. */
private val oversizedRequestHead: ReadBuffer = wire("GET / HTTP/1.1\r\nHost: h\r\nX-Long: " + "a".repeat(300) + "\r\n")

/**
 * The server against the whole contract: a GET, a chunked POST with an extension and a trailer, and a length-framed
 * PUT, pipelined, each answered at once. Every split, every room, finished and lost at every offset; one request is
 * one frame.
 */
class ServerContractTest : ContractSuite() {
    override fun machine(log: EventLog): Machine = answeringServer(log)

    override val transcript: ReadBuffer = wire(get + chunkedPost + lengthPost)
    override val frameEnds: IntArray =
        intArrayOf(get.length, get.length + chunkedPost.length, get.length + chunkedPost.length + lengthPost.length)
    override val failures: Failures = httpFailures
    override val oversizedHeader: ReadBuffer = oversizedRequestHead
}

/** An HTTP/1.0 request read until its connection closes after the response. */
class ServerHttp10ContractTest : ContractSuite() {
    override fun machine(log: EventLog): Machine = answeringServer(log)

    override val transcript: ReadBuffer = wire("POST /form HTTP/1.0\r\nContent-Length: 3\r\n\r\na=1")
    override val frameEnds: IntArray = intArrayOf(transcript.remaining())
    override val failures: Failures = httpFailures
    override val oversizedHeader: ReadBuffer = oversizedRequestHead
}
