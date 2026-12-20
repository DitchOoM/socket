package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/**
 * How a client's connection ended on a hostile response: the rule the connection ended with, how the exchange ended (the rule, or
 * [PEER_FINISHED] for an exchange that was answered whole before the bytes that broke the connection), and whether the refused
 * bytes reached the machine above a switch.
 */
internal data class ClientRefusal(
    val connection: String,
    val exchange: String,
    val reachedAbove: Boolean,
)

internal const val PEER_FINISHED = "PeerFinished"

/**
 * Response smuggling and desync vectors against the client connection: each must end the exchange and the connection with its
 * own typed failure, the same at every split of the bytes, and nothing after it may reach a later request. The request-side
 * vectors (a server reading requests) are [SmugglingTable]'s, on the request parser.
 */
internal class ClientSmugglingTable : ConformanceTable<ClientRefusal>("h1-client-smuggling") {
    override val workBudget get() = WorkBudget(base = 13, perByte = 7)

    private class Row(
        val name: String,
        val rule: String,
        val response: String,
        val settings: H1Settings = H1Settings.Default,
        val upgrade: Boolean = false,
        val exchangeFinishedFirst: Boolean = false,
    )

    private val get = requestHead(Method.Get, "/", "Host" to "h")
    private val small = H1Settings.Default.withHeadLimits(HeadLimits.Default.withMaxHeadBytes(128.bytes).withMaxFields(4))

    private val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"

    private val rows =
        listOf(
            Row(
                "contentLengthAndTransferEncodingTogether#1",
                "ContentLengthWithTransferEncoding",
                "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "contentLengthAndTransferEncodingTogether#2",
                "ContentLengthWithTransferEncoding",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "contentLengthAndTransferEncodingTogether#3",
                "ContentLengthWithTransferEncoding",
                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nTransfer-Encoding: identity\r\n\r\n",
            ),
            Row(
                "contentLengthsThatDisagreeOrAreNotACount#1",
                "InvalidContentLength",
                "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nContent-Length: 5\r\n\r\nabcde",
            ),
            Row(
                "contentLengthsThatDisagreeOrAreNotACount#2",
                "InvalidContentLength",
                "HTTP/1.1 200 OK\r\nContent-Length: 4, 5\r\n\r\nabcde",
            ),
            Row("contentLengthsThatDisagreeOrAreNotACount#3", "InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: +4\r\n\r\nabcd"),
            Row("contentLengthsThatDisagreeOrAreNotACount#4", "InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n"),
            Row("contentLengthsThatDisagreeOrAreNotACount#5", "InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: 0x10\r\n\r\n"),
            Row(
                "contentLengthsThatDisagreeOrAreNotACount#6",
                "InvalidContentLength",
                "HTTP/1.1 200 OK\r\nContent-Length: 99999999999999999999\r\n\r\n",
            ),
            Row("contentLengthsThatDisagreeOrAreNotACount#7", "InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length:\r\n\r\n"),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#1",
                "UnsupportedTransferCoding",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\nxx",
            ),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#2",
                "UnsupportedTransferCoding",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: gzip\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#3",
                "UnsupportedTransferCoding",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#4",
                "ChunkedTwice",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#5",
                "InvalidTransferEncoding",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked;q=1\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#6",
                "InvalidTransferEncoding",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: ,\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "transferEncodingsThisSideCannotUndoOrThatChunkTwice#7",
                "TransferEncodingInHttp10",
                "HTTP/1.0 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            ),
            Row("lineFoldingAndStrayLineEnds#1", "ObsFold", "HTTP/1.1 200 OK\r\nX: a\r\n b\r\nContent-Length: 0\r\n\r\n"),
            Row("lineFoldingAndStrayLineEnds#2", "WhitespaceBeforeFirstField", "HTTP/1.1 200 OK\r\n Content-Length: 0\r\n\r\n"),
            Row("lineFoldingAndStrayLineEnds#3", "BareLf", "HTTP/1.1 200 OK\nContent-Length: 0\r\n\r\n"),
            Row("lineFoldingAndStrayLineEnds#4", "BareLf", "HTTP/1.1 200 OK\r\nContent-Length: 0\n\r\n"),
            Row("lineFoldingAndStrayLineEnds#5", "BareCr", "HTTP/1.1 200 OK\r\nX: a\rb\r\nContent-Length: 0\r\n\r\n"),
            Row("lineFoldingAndStrayLineEnds#6", "WhitespaceBeforeColon", "HTTP/1.1 200 OK\r\nContent-Length : 5\r\n\r\nabcde"),
            Row("lineFoldingAndStrayLineEnds#7", "InvalidFieldName", "HTTP/1.1 200 OK\r\nCon[tent: 1\r\n\r\n"),
            Row("lineFoldingAndStrayLineEnds#8", "InvalidFieldValue", "HTTP/1.1 200 OK\r\nX: a\u0000b\r\nContent-Length: 0\r\n\r\n"),
            Row("statusLinesThatAreNotHttp11#1", "InvalidStatusLine", "HTTP/1.1 99 Low\r\n\r\n"),
            Row("statusLinesThatAreNotHttp11#2", "InvalidStatusLine", "HTTP/1.1 2000 OK\r\n\r\n"),
            Row("statusLinesThatAreNotHttp11#3", "InvalidStatusLine", "http/1.1 200 OK\r\n\r\n"),
            Row("statusLinesThatAreNotHttp11#4", "UnsupportedVersion", "HTTP/2.0 200 OK\r\n\r\n"),
            Row("chunkedFramingThatIsNotChunked#1", "InvalidChunkSize", "${chunked}zz\r\nab\r\n0\r\n\r\n"),
            Row("chunkedFramingThatIsNotChunked#2", "InvalidChunkSize", "${chunked}1000000000000000\r\n"),
            Row("chunkedFramingThatIsNotChunked#3", "InvalidChunkSize", "$chunked-1\r\n"),
            Row("chunkedFramingThatIsNotChunked#4", "InvalidChunkExtension", "${chunked}2;=x\r\nab\r\n0\r\n\r\n"),
            Row("chunkedFramingThatIsNotChunked#5", "MissingChunkDataEnd", "${chunked}2\r\nabc\r\n0\r\n\r\n"),
            Row("chunkedFramingThatIsNotChunked#6", "BareLf", "${chunked}2\nab\r\n0\r\n\r\n"),
            Row("chunkedFramingThatIsNotChunked#7", "ObsFold", "${chunked}0\r\nX: a\r\n b\r\n\r\n"),
            Row("chunkedFramingThatIsNotChunked#8", "Overrun", chunked + "1;" + "a".repeat(5000) + "\r\nx\r\n0\r\n\r\n"),
            Row(
                "headsPastTheirBoundsAreRefusedBeforeTheyAreHeld#1",
                "Overrun",
                "HTTP/1.1 200 OK\r\nX: " + "a".repeat(200) + "\r\n\r\n",
                settings = small,
            ),
            Row(
                "headsPastTheirBoundsAreRefusedBeforeTheyAreHeld#2",
                "Overrun",
                "HTTP/1.1 200 OK\r\nA: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\nE: 1\r\n\r\n",
                settings = small,
            ),
            Row(
                "headsPastTheirBoundsAreRefusedBeforeTheyAreHeld#3",
                "Overrun",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nA: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\nE: 1\r\n\r\n",
                settings = small,
            ),
            Row(
                "responsesNobodyAskedFor#1",
                "UnexpectedResponse",
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nokHTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nevil",
                exchangeFinishedFirst = true,
            ),
            Row(
                "responsesNobodyAskedFor#2",
                "UnexpectedResponse",
                "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nxy",
                exchangeFinishedFirst = true,
            ),
            Row("responsesNobodyAskedFor#3", "UnexpectedResponse", "HTTP/1.1 204 No Content\r\n\r\n\r\n", exchangeFinishedFirst = true),
            Row(
                "responsesNobodyAskedFor#4",
                "UnexpectedResponse",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nHTTP/1.1 200 OK\r\n\r\n",
                exchangeFinishedFirst = true,
            ),
            Row("responsesNobodyAskedFor#5", "UnrequestedSwitch", "HTTP/1.1 101 Switching Protocols\r\nUpgrade: h2c\r\n\r\nPRI"),
        )

    private val byId: Map<CaseId, Row> = rows.associateBy { CaseId.Rfc(9112, "client-smuggling", it.name) }

    override val cases: List<Case<ClientRefusal>> =
        rows.map {
            Case(
                CaseId.Rfc(9112, "client-smuggling", it.name),
                script { peer(wire(it.response)) },
                ClientRefusal(it.rule, if (it.exchangeFinishedFirst) PEER_FINISHED else it.rule, false),
            )
        }

    override fun observe(
        case: Case<ClientRefusal>,
        steps: List<Step>,
    ): ClientRefusal {
        val row = byId.getValue(case.id)
        val request = if (row.upgrade) requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket") else get
        val out = runCase(ClientCase(row.rule, request, textOf(steps), settings = row.settings, upgrade = row.upgrade), cutsOf(steps))
        val verdict = out.substringAfterLast("end(")
        val exchange = out.substringAfter("exchange ").substringBefore(";")
        return ClientRefusal(
            if (verdict.contains(row.rule)) row.rule else verdict,
            when {
                exchange.startsWith(PEER_FINISHED) -> PEER_FINISHED
                exchange.contains(row.rule) -> row.rule
                else -> exchange
            },
            out.contains("above opened"),
        )
    }
}
