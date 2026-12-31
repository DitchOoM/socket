package com.ditchoom.http.json

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Origin
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpAnswered
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.SuccessStatus
import com.ditchoom.http.api.WithHead
import com.ditchoom.http.client.CallProgress
import com.ditchoom.http.client.CallState
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.answered
import com.ditchoom.http.client.http
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The generated client's results against a real HTTP/1.1 server over a real TCP socket: one answer per case. The same
 * cases on the fake network under virtual time are the next step.
 */
class GeneratedResultTest {
    private val pool = Executors.newFixedThreadPool(2)
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = pool
            createContext("/") { ex -> answer(ex) }
            start()
        }
    private val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
    private val http = client(HttpSettings.Default)

    private fun client(settings: HttpSettings) =
        owner.http(
            TcpConnection.transport(Dial("127.0.0.1", server.address.port), ClientTls.Plaintext, config = TransportConfig.Default),
            Origin.Http("127.0.0.1", server.address.port),
            BufferFactory.managed(),
            settings,
        )

    private val api = ResultApi(http, Json)

    private fun answer(ex: HttpExchange) {
        ex.requestBody.readBytes()
        val id = ex.requestURI.rawPath.substringAfterLast('/')
        if (id == "16") return ex.close() // the server hangs up: no answer
        val (status, text) =
            when (id) {
                "7" -> 200 to """{"id":7,"name":"seven"}"""
                "8" -> 201 to """{"id":8,"name":"eight"}"""
                "9" -> 404 to """{"error":"no item"}"""
                "10" -> 409 to "taken"
                "11" -> 429 to "slow down"
                "12" -> 503 to "later"
                "14" -> 200 to """{"id":"not a number","name":"bad"}"""
                "15" -> 499 to "closed"
                "17" -> 418 to "teapot"
                "30" -> 409 to """{"name":"bob"}"""
                "31" -> 404 to """{"ignored":"content"}"""
                "32" -> 422 to """{"type":"com.ditchoom.http.json.NameRefused.Invalid.TooLong","max":5}"""
                "33" -> 409 to "not json at all"
                "34" -> 422 to """{"type":"com.ditchoom.http.json.NameRefused.Invalid.Empty"}"""
                "35" -> 200 to """{"id":35,"name":"thirty-five"}"""
                "36" -> 503 to "later"
                "ping" -> 204 to ""
                else -> 500 to "oops"
            }
        if (id == "11") ex.responseHeaders.add("retry-after", "5")
        val bytes = text.encodeToByteArray()
        ex.responseHeaders.add("content-type", "application/json")
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
    }

    @AfterTest
    fun stop() {
        runBlocking { owner.shutdown(Shutdown.Immediate) }
        server.stop(0)
        pool.shutdownNow()
    }

    @Test
    fun aSuccessHasItsValueAndItsExactStatus() =
        runBlocking {
            val ok = api.item(7)
            assertIs<HttpResult.Success<Item>>(ok)
            assertEquals("seven", ok.value.name)
            assertEquals(Status.Ok, ok.status)
            val created = api.item(8)
            assertIs<HttpResult.Success<Item>>(created)
            assertEquals(Status.Created, created.status)
            val none = api.ping()
            assertIs<HttpResult.Success<Unit>>(none)
            assertEquals(Status.NoContent, none.status)
        }

    @Test
    fun aFailureKeepsItsHeadAndTheStartOfItsContent() =
        runBlocking {
            val missing = api.item(9)
            assertIs<HttpResult.ClientError.NotFound>(missing)
            assertEquals(Status.NotFound, missing.head.status)
            assertEquals("""{"error":"no item"}""", missing.content.decodeToString())
        }

    @Test
    fun aSuccessAsksForItsHeadInTheReturnType() =
        runBlocking {
            val got = api.itemWithHead(8)
            assertIs<HttpResult.Success<WithHead<Item>>>(got)
            assertEquals("eight", got.value.value.name)
            assertEquals(Status.Created, got.value.head.status)
            assertEquals(Status.Created, got.status)
        }

    @Test
    fun theClientsEvidenceLimitCutsWhatAnUnreadableAnswerKeeps() =
        runBlocking {
            val five = HttpSettings.Default.withEvidence(HttpSettings.Default.evidence.withPerFailureBytes(5))
            val small = ResultApi(client(five), Json)
            val bad = small.item(14)
            assertIs<HttpResult.Unreadable>(bad)
            assertEquals(5, bad.content.size)
            assertTrue(bad.content.truncated)
        }

    @Test
    fun anUndeclaredStatusIsItsCase() =
        runBlocking {
            assertIs<HttpResult.ClientError.NotFound>(api.item(9))
            assertIs<HttpResult.ClientError.Conflict>(api.item(10))
            assertIs<HttpResult.ServerError.ServiceUnavailable>(api.item(12))
            val other = api.item(17)
            assertIs<HttpResult.ClientError.Other>(other)
            assertEquals(Status(418), other.status)
            val failed = api.item(99)
            assertIs<HttpResult.ServerError.InternalServerError>(failed)
            Unit
        }

    @Test
    fun theRetryTimeComesFromTheResponse() =
        runBlocking {
            val limited = api.item(11)
            assertIs<HttpResult.ClientError.TooManyRequests>(limited)
            val hint = limited.retryAfter
            assertIs<RetryHint.After>(hint)
            assertEquals(5.seconds, hint.delay)
            assertEquals(RetryHint.Unstated, (api.item(12) as HttpResult.ServerError.ServiceUnavailable).retryAfter)
        }

    @Test
    fun aGeneratedMethodTellsWhatItsCallDoes() =
        runBlocking {
            for ((id, status) in listOf(7L to 200, 9L to 404, 12L to 503)) {
                val ended = CompletableDeferred<Pair<CallProgress, CallState>>()
                val first = AtomicReference<CallState>()
                val track =
                    CallTracking.Default.onState { call, state ->
                        first.compareAndSet(null, state)
                        if (state is CallState.Ended) ended.complete(call to state)
                    }
                api.followed(id, track).let { }
                val (call, end) = ended.await()
                assertEquals(CallState.Queued.ForApp, first.get())
                assertEquals(Status(status), assertIs<CallState.Ended.Completed>(end).status)
                assertEquals(1, call.attempts)
            }
            assertIs<HttpResult.Success<Item>>(api.followed(7)).let { }
        }

    @Test
    fun aDeclaredStatusIsRefusedWithItsCaseAndTheOthersStayTheirOwn() =
        runBlocking {
            val noItem = api.itemOr(9)
            assertIs<HttpResultOr.Refused<ItemRefused>>(noItem)
            assertEquals(ItemRefused.NoItem, noItem.error)
            assertEquals(Status.NotFound, noItem.status)
            assertEquals(ItemRefused.Taken, (api.itemOr(10) as HttpResultOr.Refused<ItemRefused>).error)
            assertEquals(ItemRefused.Gone, (api.itemOr(15) as HttpResultOr.Refused<ItemRefused>).error)
            assertIs<HttpResult.ServerError.ServiceUnavailable>(api.itemOr(12))
            assertIs<HttpResult.ClientError.TooManyRequests>(api.itemOr(11))
            assertIs<HttpResult.Success<Item>>(api.itemOr(7))
            Unit
        }

    @Test
    fun contentThatDoesNotDecodeIsUnreadableWithACopyAndNoContentInText() =
        runBlocking {
            val bad = api.item(14)
            assertIs<HttpResult.Unreadable>(bad)
            assertEquals(Status.Ok, bad.status)
            assertTrue(bad.content.size > 0)
            assertEquals("""{"id":"not a number","name":"bad"}""", bad.content.decodeToString())
            assertFalse(bad.toString().contains("not a number"), bad.toString())
        }

    @Test
    fun aServerThatHangsUpIsNoResponseAndAClosedClientIsNotSent() =
        runBlocking {
            val hungUp = api.item(16)
            assertIs<HttpResult.NoResponse>(hungUp)
            owner.shutdown(Shutdown.Immediate)
            val closed = api.item(7)
            assertIs<HttpResult.NotSent>(closed)
            assertFalse(closed is HttpAnswered)
        }

    /** An interceptor that answers from a cache with a plain `CallResult.ok`, which says no status. */
    private val cachedWithoutStatus =
        object : Interceptor {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <R> intercept(
                call: CallInfo,
                attempt: Attempt<R>,
            ): CallResult<R> = CallResult.ok(Item(1, "cached") as R)
        }

    @Test
    fun anAnswerWithoutTheNetworkAndWithoutAStatusIsNotAGuessedSuccess() =
        runBlocking {
            val got = ResultApi(http.intercept(cachedWithoutStatus), Json).item(7)
            assertFalse(got is HttpResult.Success<*>, "a 200 was guessed for an answer that named no status: $got")
            assertIs<HttpResult.NoResponse>(got)
            Unit
        }

    @Test
    fun anAnswerWithoutTheNetworkSaysItsStatus() =
        runBlocking {
            val stored =
                object : Interceptor {
                    @Suppress("UNCHECKED_CAST")
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> = call.answered(Item(1, "stored") as R, SuccessStatus.Created)
                }
            val api = ResultApi(http.intercept(stored), Json)
            val got = api.item(7)
            assertIs<HttpResult.Success<Item>>(got)
            assertEquals("stored", got.value.name)
            assertEquals(Status.Created, got.status)
            val withHead = api.itemWithHead(7)
            assertIs<HttpResult.Success<WithHead<Item>>>(withHead)
            assertEquals(Status.Created, withHead.value.head.status)
            Unit
        }

    @Test
    fun aDeclaredErrorIsReadFromItsContent() =
        runBlocking {
            val names = NameApi(http, Json)
            val taken = names.name(30)
            assertIs<HttpResultOr.Refused<NameRefused>>(taken)
            val case = taken.error
            assertIs<NameRefused.NameTaken>(case)
            assertEquals("bob", case.name)
            assertEquals(Status.Conflict, taken.status)
            val tooLong = (names.name(32) as HttpResultOr.Refused<NameRefused>).error
            assertIs<NameRefused.Invalid.TooLong>(tooLong)
            assertEquals(5, tooLong.max)
            assertEquals(NameRefused.Invalid.Empty, (names.name(34) as HttpResultOr.Refused<NameRefused>).error)
        }

    @Test
    fun anObjectCaseIgnoresTheContent() =
        runBlocking {
            val none = NameApi(http, Json).name(31)
            assertIs<HttpResultOr.Refused<NameRefused>>(none)
            assertEquals(NameRefused.NoName, none.error)
        }

    @Test
    fun declaredContentThatDoesNotDecodeIsUnreadable() =
        runBlocking {
            val bad = NameApi(http, Json).name(33)
            assertIs<HttpResult.Unreadable>(bad)
            assertEquals(Status.Conflict, bad.status)
            assertEquals("not json at all", bad.content.decodeToString())
            assertFalse(bad.toString().contains("not json"), bad.toString())
        }

    @Test
    fun aStatusNobodyDeclaredAndASuccessAreStillTheirOwnCases() =
        runBlocking {
            val names = NameApi(http, Json)
            assertIs<HttpResult.Success<Item>>(names.name(35))
            assertIs<HttpResult.ServerError.ServiceUnavailable>(names.name(36))
            Unit
        }
}
