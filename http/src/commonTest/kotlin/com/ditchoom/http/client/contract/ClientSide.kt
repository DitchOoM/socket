package com.ditchoom.http.client.contract

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Method
import com.ditchoom.http.Trailers
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpFailed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.testkit.client.CallEnd
import com.ditchoom.http.testkit.client.CallRun
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.FinalHead
import com.ditchoom.http.valueText
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.TransferTotal

/** What an app does with one [CallScript] through the public client, and what it can say of it. */
internal class ClientSide(
    private val http: HttpClient,
    /** Told once the head of the answer was heard, for a server that cuts the connection and must not do it before. */
    private val headHeard: kotlinx.coroutines.CompletableDeferred<Unit> = kotlinx.coroutines.CompletableDeferred(Unit),
) {
    private val body = StringBuilder()
    private var trailers = emptyList<Pair<String, String>>()

    suspend fun call(
        url: Url,
        script: CallScript,
    ): HttpResult<Unit> {
        val request =
            if (script.upload.isEmpty()) {
                HttpRequest.of(Method.Get, url)
            } else {
                HttpRequest.of(Method.Post, url).withContent(
                    HttpContent.streamed("text/plain", TransferTotal.Known(script.upload.length.bytes)) {
                        write { writeText(script.upload) }.let { }
                    },
                )
            }
        return http.send(request) {
            headHeard.complete(Unit)
            this@ClientSide.body.clear()
            body.readEach { this@ClientSide.body.append(readString()) }
            val after = trailers()
            if (after is Trailers.Received) {
                this@ClientSide.trailers =
                    (0 until after.fields.size).map {
                        after.fields
                            .name(it)
                            .text
                            .lowercase() to after.fields.valueText(it)
                    }
            }
        }
    }

    fun run(
        result: HttpResult<Unit>,
        peerGot: String,
        buffersOut: Int,
    ): CallRun {
        fun of(
            head: FinalHead,
            body: String,
            end: CallEnd,
        ) = CallRun(emptyList(), head, body, trailers, end, peerGot, buffersOut)
        return when (result) {
            is HttpResult.Success -> of(FinalHead.Heard(result.status.code), body.toString(), CallEnd.Ended(End.PeerFinished))
            is HttpResult.Incomplete -> of(FinalHead.Heard(result.status.code), body.toString(), CallEnd.Ended(result.why))
            is HttpFailed ->
                of(
                    FinalHead.Heard(result.status.code),
                    result.content.decodeToString(),
                    if (result.content.truncated) CallEnd.NotEnded else CallEnd.Ended(End.PeerFinished),
                )
            is HttpResult.NotSent -> of(FinalHead.NotHeard, "", ended(result.why))
            is HttpResult.NoResponse -> of(FinalHead.NotHeard, "", ended(result.why))
        }
    }

    private fun ended(why: Failure): CallEnd = if (why is End) CallEnd.Ended(why) else CallEnd.NotEnded
}
