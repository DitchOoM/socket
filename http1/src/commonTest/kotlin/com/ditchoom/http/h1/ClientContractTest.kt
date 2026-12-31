package com.ditchoom.http.h1

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.AnsweredLater
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HeadTooLarge
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.Unsupported
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.ScriptedContent
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.testkit.ContractSuite
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.Failures

/** Settings small enough that an oversized head is cheap to build, large enough for every transcript here. */
internal val contractSettings: H1Settings = H1Settings.Default.withHeadLimits(HeadLimits.Default.withMaxHeadBytes(256.bytes))

internal val httpFailures: Failures =
    Failures.of(
        NotProcessed(EndCode.None),
        AnsweredLater(Status.ServiceUnavailable, RetryHint.Unstated, Evidence.None),
        End.Lost(LossKind.Other),
        HeadTooLarge(HttpLimit.HeadBytes, 300, 256),
        Unsupported(HttpVersion.Http10),
    )

/** A head past [contractSettings]' 256 bytes, with no empty line. */
internal val oversizedResponseHead: ReadBuffer = wire("HTTP/1.1 200 OK\r\nX-Long: " + "a".repeat(300) + "\r\n")

/**
 * The client against the whole contract, a GET answered by an interim 103 then a chunked 200 with extensions and a
 * trailer: every split of it, every room, finished and lost at every offset. One exchange is one frame.
 */
class ClientChunkedContractTest : ContractSuite() {
    override fun machine(log: EventLog): Machine {
        val client = H1Client(contractSettings, testMemory)
        val begun = client.send(requestHead(Method.Get, "/wiki", "Host" to "example.org"), MessageContent.None, LoggedResponse(log))
        check(begun == Begun.Started)
        return LoggedClient(client, log)
    }

    override val transcript: ReadBuffer =
        wire(
            "HTTP/1.1 103 Early Hints\r\nLink: </s.css>; rel=preload\r\n\r\n" +
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: X-Sum\r\n\r\n" +
                "4;x=\"1\"\r\nWiki\r\n5\r\npedia\r\n0\r\nX-Sum: 9\r\n\r\n",
        )

    override val frameEnds: IntArray = intArrayOf(transcript.remaining())
    override val failures: Failures = httpFailures
    override val oversizedHeader: ReadBuffer = oversizedResponseHead
}

/** The client against the contract with a POST whose content is framed by Content-Length, answered by a length-framed 201. */
class ClientLengthContractTest : ContractSuite() {
    override fun machine(log: EventLog): Machine {
        val client = H1Client(contractSettings, testMemory)
        val head = requestHead(Method.Post, "/items", "Host" to "example.org", "Content-Length" to "7")
        check(client.send(head, ScriptedContent(listOf("{\"a\"", ":1}")), LoggedResponse(log)) == Begun.Started)
        return LoggedClient(client, log)
    }

    override val transcript: ReadBuffer = wire("HTTP/1.1 201 Created\r\nContent-Length: 11\r\nX-Id: 7\r\n\r\n{\"id\":\"7\"}\n")
    override val frameEnds: IntArray = intArrayOf(transcript.remaining())
    override val failures: Failures = httpFailures
    override val oversizedHeader: ReadBuffer = oversizedResponseHead
}

/** A HEAD whose answer declares a length it does not carry (RFC 9112 §6.3 rule 1), then a 204 and a 304 alike. */
class ClientHeadContractTest : ContractSuite() {
    override fun machine(log: EventLog): Machine {
        val client = H1Client(contractSettings, testMemory)
        check(client.send(requestHead(Method.Head, "/", "Host" to "h"), MessageContent.None, LoggedResponse(log)) == Begun.Started)
        return LoggedClient(client, log)
    }

    override val transcript: ReadBuffer = wire("HTTP/1.1 200 OK\r\nContent-Length: 1234\r\nContent-Type: text/html\r\n\r\n")
    override val frameEnds: IntArray = intArrayOf(transcript.remaining())
    override val failures: Failures = httpFailures
    override val oversizedHeader: ReadBuffer = oversizedResponseHead
}
