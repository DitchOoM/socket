package com.ditchoom.http.json

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpResponse
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.Route
import com.ditchoom.http.client.http
import com.ditchoom.io.readEach
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.Lending
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one generated call allocates once warm, on one thread: the caller's coroutine started on a reused completion,
 * the connection pumped inline (an Unconfined pool dispatcher over a scripted origin), the response fed from a reused
 * buffer. Each round is measured alone and the smallest is gated (a JIT compile request charges one round, a per-call
 * allocation every round). `jvmAllocationC1Test` runs it again with -XX:TieredStopAtLevel=1, so a gate cannot pass only
 * through C2's escape analysis.
 */
@OptIn(com.ditchoom.io.ExperimentalIoApi::class)
class GeneratedGetAllocationTest {
    private val net = VirtualTransport(VirtualClock())
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
    private val http =
        owner.http(
            net,
            Origin.Http("api.example.test"),
            BufferFactory.managed(),
            HttpSettings.Default.withDispatcher(Dispatchers.Unconfined),
        )
    private val api = ItemApi(http, Json)
    private val results = ResultApi(http, Json)
    private lateinit var link: MachineHarness

    private var answered = 0L
    private val completion =
        object : Continuation<Any?> {
            override val context: CoroutineContext get() = EmptyCoroutineContext

            override fun resumeWith(result: Result<Any?>) {
                val v = result.getOrThrow()
                answered += if (v is Item) v.id else 1
            }
        }

    private val json = wire("HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: 23\r\n\r\n{\"id\":7,\"name\":\"seven\"}")
    private val empty = wire("HTTP/1.1 204 No Content\r\n\r\n")

    private val itemCall: suspend () -> Any? = { api.item(7).getOrElse { error("$it") } }
    private val pingCall: suspend () -> Any? = { api.ping().getOrElse { error("$it") } }
    private val resultItemCall: suspend () -> Any? = { results.item(7) }
    private val resultPingCall: suspend () -> Any? = { results.ping() }
    private val nothing: suspend () -> Any? = { 1 }
    private val route = Route(Method.Get, ReplaySafety.Safe)
    private val handCall: suspend () -> Any? = { handPing().getOrElse { error("$it") } }

    /** What the processor writes for `ping`, by hand. */
    private suspend fun handPing(): Outcome<Unit> {
        val call = http.begin(route)
        call.path("/ping")
        return call.read(Bodies.Discard)
    }

    private val lentRead: suspend HttpResponse.() -> Int = {
        body.readEach { skip() }
        1
    }
    private val lentCall: suspend () -> Any? = { api.lent(lentRead) }
    private val handLentCall: suspend () -> Any? = { handLent(lentRead) }
    private val lentAnswer = wire("HTTP/1.1 200 OK\r\ncontent-length: 4\r\n\r\nabcd")

    /** What the processor writes for `lent`, by hand. */
    private suspend fun <T> handLent(read: suspend HttpResponse.() -> T): HttpResult<T> {
        val call = http.begin(route)
        call.path("/lent")
        return call.readLent { read() }
    }

    private val decoder = JsonBody.decoder(Json, Item.serializer())
    private val content = wire("{\"id\":7,\"name\":\"seven\"}")
    private val decodeOnly: suspend () -> Any? = {
        content.position(0)
        decoder.decode(content, BufferFactory.managed())
    }

    private fun wire(text: String): ReadBuffer = text.toReadBuffer()

    private fun once(
        call: suspend () -> Any?,
        response: ReadBuffer?,
    ) {
        call.startCoroutine(completion)
        if (response == null) return
        if (!::link.isInitialized) {
            link = net.open()
            // The harness's own check of lent slices costs 24 B for each slice: not the client's.
            link.lending = Lending.Unchecked
        }
        link.discardOutput()
        response.position(0)
        link.feed(response)
    }

    private fun perCall(
        call: suspend () -> Any?,
        response: ReadBuffer?,
    ): LongArray {
        repeat(WARM_UP * PER_ROUND) { once(call, response) }
        val id = Thread.currentThread().id
        return LongArray(ROUNDS) {
            val start = AllocationWindows.allocatedBytes(id)
            repeat(PER_ROUND) { once(call, response) }
            (AllocationWindows.allocatedBytes(id) - start) / PER_ROUND
        }
    }

    @AfterTest
    fun close() {
        runBlocking { owner.shutdown(Shutdown.Immediate) }
    }

    @Test
    fun aGeneratedGetAllocatesAtMostItsPinnedBytes() {
        val before = answered
        once(itemCall, json)
        assertEquals(7, answered - before, "the call answered the decoded item")
        val baseline = perCall(nothing, null).min()
        val discard = perCall(pingCall, empty).min()
        val item = perCall(itemCall, json).min()
        val hand = perCall(handCall, empty).min()
        val codec = perCall(decodeOnly, null).min()
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        println(
            "ALLOC per call (${if (c1) "C1" else "C2"}, min of $ROUNDS rounds of $PER_ROUND): start-only=$baseline B, " +
                "hand-driven Exchange GET Unit=$hand B, generated GET Unit=$discard B, generated GET JSON Item=$item B, " +
                "JSON decode alone=$codec B",
        )
        // Pinned from JDK 25 (Zulu) on Apple silicon (measured 200 B and 800 B, the same under C1 and C2): a regression
        // fails here. Over the start: the generated method's one frame and the Outcome it boxes to resume its caller
        // (56 B), and the wait for the response (suspendCancellableCoroutine's continuation, its cancel handler and
        // completed state, 96 B); JSON adds kotlinx-serialization's decode (616 B) and the Ok holding the value.
        val (unitCeiling, itemCeiling) = 200L to 848L
        assertTrue(discard <= unitCeiling, "generated GET Unit: $discard B per call > $unitCeiling B")
        assertTrue(item <= itemCeiling, "generated GET JSON: $item B per call > $itemCeiling B")
        // `receive` is inlined into the generated method: no frame over the same method by hand.
        assertTrue(discard <= hand, "the generated method costs ${discard - hand} B over the hand-driven Exchange")
    }

    @Test
    fun aSuccessAsAResultCostsTheOneSuccessObjectOverTheOutcome() {
        once(resultItemCall, json)
        val outcomeItem = perCall(itemCall, json).min()
        val resultItem = perCall(resultItemCall, json).min()
        val outcomePing = perCall(pingCall, empty).min()
        val resultPing = perCall(resultPingCall, empty).min()
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        println(
            "ALLOC per call (${if (c1) "C1" else "C2"}): Outcome JSON Item=$outcomeItem B, HttpResult JSON Item=$resultItem B, " +
                "Outcome Unit=$outcomePing B, HttpResult Unit=$resultPing B",
        )
        // The result of a plain success is its Success object (header 12, value 4, status 4: 24 B) and nothing more: no head, no
        // content copy, no map lookup.
        assertTrue(resultItem <= outcomeItem + SUCCESS_BYTES, "HttpResult JSON: $resultItem B > $outcomeItem B + $SUCCESS_BYTES B")
        assertTrue(resultPing <= outcomePing + SUCCESS_BYTES, "HttpResult Unit: $resultPing B > $outcomePing B + $SUCCESS_BYTES B")
    }

    @Test
    fun aGeneratedMethodThatLendsItsAnswerCostsWhatTheSameCallByHandCosts() {
        once(lentCall, lentAnswer)
        val generated = perCall(lentCall, lentAnswer).min()
        val hand = perCall(handLentCall, lentAnswer).min()
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        println("ALLOC per call (${if (c1) "C1" else "C2"}): generated lent GET=$generated B, the same call by hand=$hand B")
        assertEquals(hand, generated, "the generated method costs ${generated - hand} B over the same call by hand")
        // Pinned from JDK 25 on Apple silicon (456 B under C2, 512 B under C1): a regression of the lend itself fails here too.
        assertTrue(generated <= LENT_CEILING, "a lent GET: $generated B per call > $LENT_CEILING B")
    }

    private companion object {
        const val WARM_UP = 20
        const val ROUNDS = 8
        const val PER_ROUND = 2_000
        const val SUCCESS_BYTES = 24L
        const val LENT_CEILING = 520L
    }
}
