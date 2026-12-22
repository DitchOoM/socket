package com.ditchoom.http.testkit.client

import com.ditchoom.buffer.readText
import com.ditchoom.http.HttpVersion
import com.ditchoom.outcome.End
import kotlin.jvm.JvmInline
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** How the scripted server ends its response. */
public enum class ResponseEnd {
    /** The whole body, then the end of the response (with the trailers, where the script has any). */
    Whole,

    /** The peer ends the exchange part way through the body: a reset in HTTP/2 and HTTP/3, a closed connection in HTTP/1.1. */
    CutMidBody,
}

/**
 * One call against a scripted server: the client sends [upload] as its request content (a GET with none when it is empty), the server
 * answers with the [interim] heads, then [status], then [body] a chunk at a time, then [trailers] (a response with trailers is chunked in
 * HTTP/1.1), unless [end] cuts it.
 */
public class CallScript(
    public val upload: String = "",
    public val interim: List<Int> = emptyList(),
    public val status: Int = 200,
    public val body: List<String> = listOf("hel", "lo"),
    public val trailers: List<Pair<String, String>> = emptyList(),
    public val end: ResponseEnd = ResponseEnd.Whole,
) {
    override fun toString(): String =
        "CallScript(upload=${upload.length}, interim=$interim, $status, ${body.size} chunks, ${trailers.size} trailers, $end)"
}

/** The final head the call layer heard. */
public sealed interface FinalHead {
    public data object NotHeard : FinalHead

    @JvmInline
    public value class Heard(
        public val status: Int,
    ) : FinalHead
}

/** Whether the call layer was told the exchange ended, and how. */
public sealed interface CallEnd {
    public data object NotEnded : CallEnd

    @JvmInline
    public value class Ended(
        public val end: End,
    ) : CallEnd
}

/** What one [CallScript] came to as the app saw it, and what the server saw of the request. */
public class CallRun(
    /** The statuses of the interim heads, in the order they were heard. */
    public val interims: List<Int>,
    public val head: FinalHead,
    /** The body pieces heard, joined. */
    public val body: String,
    /** The trailers heard (lower-case names), in order. */
    public val trailers: List<Pair<String, String>>,
    /** How the exchange ended, as the call layer was told. */
    public val end: CallEnd,
    /** The request content the server received. */
    public val peerGot: String,
    /** Pooled buffers the exchange took and has not given back. */
    public val buffersOut: Int,
)

/** Whether the side a rig hears a call from is told of interim (1xx) heads. */
public enum class InterimsHeard {
    /** Each as it comes: what a connection's lane says. */
    EachOne,

    /** Not at all: a client whose callers get final answers only. */
    None,
}

/** A version's client and its scripted server: what [HttpClientContract] needs beyond [EarlyAnswerRig]. */
public interface HttpClientRig : EarlyAnswerRig {
    /** Whether [CallRun.interims] can hold any. */
    public val interims: InterimsHeard get() = InterimsHeard.EachOne

    /** Runs [script] through the version's `ClientLane` and says what came of it. */
    public suspend fun call(script: CallScript): CallRun
}

/**
 * What every version's client connection does for one call, the same rows in every HTTP version, through the lane the call layer uses
 * ([com.ditchoom.http.ClientLane]); it also runs the [EarlyAnswerContract] rows. A version's tests make one with its [HttpClientRig] and
 * call each row from a test of the same name; the build fails for a module that implements the lane and has no such test.
 */
public class HttpClientContract(
    private val rig: HttpClientRig,
) {
    /** The upload-while-answering rows, which every version also passes. */
    public val earlyAnswer: EarlyAnswerContract = EarlyAnswerContract(rig)

    public val version: HttpVersion get() = rig.version

    private fun CallRun.ended(): End = assertIs<CallEnd.Ended>(end, "the call layer was told the exchange ended").end

    private fun CallRun.final(): Int = assertIs<FinalHead.Heard>(head, "the call has its final head").status

    public suspend fun aCallHearsTheFinalHeadAndTheWholeBody() {
        val run = rig.call(CallScript())
        assertEquals(200, run.final())
        assertEquals("hello", run.body)
        assertEquals(End.PeerFinished, run.ended())
        assertEquals(0, run.buffersOut, "every piece is released")
    }

    public suspend fun anErrorStatusIsAnAnswerLikeAnyOther() {
        val run = rig.call(CallScript(status = 503, body = listOf("busy")))
        assertEquals(503, run.final())
        assertEquals("busy", run.body)
        assertEquals(End.PeerFinished, run.ended())
    }

    public suspend fun aRequestBodyReachesThePeerWhole() {
        val run = rig.call(CallScript(upload = "aaaabbbbcccc", status = 201, body = listOf("ok")))
        assertEquals("aaaabbbbcccc", run.peerGot)
        assertEquals(201, run.final())
        assertEquals(0, run.buffersOut, "every piece is released")
    }

    public suspend fun interimHeadsComeBeforeTheFinalOneAndAreNotIt() {
        val run = rig.call(CallScript(interim = listOf(103, 102)))
        assertEquals(if (rig.interims == InterimsHeard.EachOne) listOf(103, 102) else emptyList(), run.interims)
        assertEquals(200, run.final())
        assertEquals("hello", run.body)
    }

    public suspend fun trailersComeAfterTheBodyWithTheEnd() {
        val run = rig.call(CallScript(trailers = listOf("x-sum" to "42")))
        assertEquals("hello", run.body)
        assertEquals(listOf("x-sum" to "42"), run.trailers)
        assertEquals(End.PeerFinished, run.ended())
    }

    public suspend fun aResponseWithNoTrailersEndsWithNone() {
        val run = rig.call(CallScript())
        assertTrue(run.trailers.isEmpty(), "no trailers: ${run.trailers}")
    }

    public suspend fun aResponseCutPartWayKeepsItsHeadAndIsNotWhole() {
        val run = rig.call(CallScript(body = listOf("par", "tial"), end = ResponseEnd.CutMidBody))
        assertEquals(200, run.final(), "the head that came is kept")
        assertNotEquals(End.PeerFinished, run.ended(), "a cut response is not a whole one")
        assertEquals(0, run.buffersOut, "the pieces that came are released")
    }
}

/** What a version's rig hears through [com.ditchoom.http.ClientLane]: the events of one exchange, as the values a [CallRun] holds. */
@OptIn(com.ditchoom.buffer.InternalBufferApi::class)
public class HeardCall : com.ditchoom.http.ResponseEvents<com.ditchoom.http.ReceivedHead> {
    private val interimStatuses = ArrayList<Int>()
    private var finalStatus = 0
    private val text = StringBuilder()
    private val heardTrailers = ArrayList<Pair<String, String>>()
    private var theEnd: CallEnd = CallEnd.NotEnded

    override fun head(response: com.ditchoom.http.ReceivedHead) {
        val code = response.status.code
        if (code >= 200) finalStatus = code else interimStatuses += code
    }

    override fun piece(content: com.ditchoom.buffer.pool.ByteSegments) {
        content.forEachRun { run -> text.append(run.readText(run.remaining())) }
        content.close()
    }

    override fun ended(
        end: End,
        trailers: com.ditchoom.sansio.Fields,
    ) {
        theEnd = CallEnd.Ended(end)
        for (i in 0 until trailers.size) {
            val value = trailers.value(i)
            heardTrailers += trailers.name(i).text to value.readText(value.remaining())
        }
    }

    /** The run, once the rig has fed everything the script says. [peerGot] and [buffersOut] are the rig's. */
    public fun toRun(
        peerGot: String,
        buffersOut: Int,
    ): CallRun =
        CallRun(
            interims = interimStatuses.toList(),
            head = if (finalStatus == 0) FinalHead.NotHeard else FinalHead.Heard(finalStatus),
            body = text.toString(),
            trailers = heardTrailers.toList(),
            end = theEnd,
            peerGot = peerGot,
            buffersOut = buffersOut,
        )
}
