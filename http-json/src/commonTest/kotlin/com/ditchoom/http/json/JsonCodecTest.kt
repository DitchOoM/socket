@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.json

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.http.BadUrl
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.NoCodecFor
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.CallState
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.CodecHttp
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The verbs a client has with [JsonCodec] chosen: only a type at the call, one lookup per type, and nothing sent for a type without a serializer. */
class JsonCodecTest {
    @Serializable
    class User(
        val name: String,
    )

    @Serializable
    class NewUser(
        val name: String,
    )

    /** Not `@Serializable`. */
    class Plain(
        val name: String,
    )

    private val users = "http://users.test/users"
    private val asked = ArrayList<String>()
    private var signed = 0

    /** A client whose server answers a POST or PUT with its content, `/users` with a list, and anything else with one user. */
    private fun TestScope.api(): CodecHttp<JsonCodec> {
        val net = FakeNetwork(this)
        net.host("users.test") {
            launch {
                net
                    .bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext, config = net.config()) {
                        serve {
                            readEach {
                                val request = readString()
                                asked.add(request.substringBefore("\r\n"))
                                if ("authorization: Bearer me" in request) signed++
                                val sent = request.substringAfter("\r\n\r\n")
                                val body =
                                    when {
                                        sent.isNotEmpty() -> sent
                                        "GET /users HTTP" in request -> """[{"name":"Ada"},{"name":"Alan"}]"""
                                        "/bad" in request -> """{"nome":1}"""
                                        else -> """{"name":"Ada"}"""
                                    }
                                this@serve.write { writeText("HTTP/1.1 200 OK\r\ncontent-length: ${body.length}\r\n\r\n$body") }.let { }
                            }.let { }
                        }
                    }.let { }
            }
        }
        return net.httpClient(ConnectionScope(backgroundScope, net.config())).withCodec(JsonCodec(Json))
    }

    private fun <T> HttpResult<T>.value(): T = assertIs<HttpResult.Success<T>>(this, "$this").value

    @Test
    fun aCallNamesOnlyItsType() =
        runTest {
            val api = api()
            val user: HttpResult<User> = api.get("$users/1")
            assertEquals("Ada", user.value().name)
            assertEquals("Ada", api.get<User>(Url("$users/1")).value().name)
            assertEquals(listOf("Ada", "Alan"), api.get<List<User>>(users).value().map { it.name })
            assertEquals("Grace", api.post<NewUser, User>(users, NewUser("Grace")).value().name)
            assertEquals("Edsger", api.put<NewUser, User>("$users/2", NewUser("Edsger")).value().name)
            assertEquals("Ada", api.send<User>(HttpRequest.of(Method.Delete, "$users/1")).value().name)
            assertEquals("""{"name":"Ada"}""", api.get("$users/1", Bodies.Text).value(), "one call with another decoder")
        }

    /** One origin's credentials and the short verbs together. */
    @Test
    fun anOriginWithItsOwnStepHasTheSameVerbs() =
        runTest {
            val http = api().client
            val api =
                http
                    .at(Origin.Http("users.test"))
                    .step {
                        fields,
                        _,
                        ->
                        fields.add(FieldNames.Authorization, "Bearer me")
                    }.withCodec(JsonCodec(Json))
            val user: HttpResult<User> = api.get(RequestTarget("/users/1"))
            assertEquals("Ada", user.value().name)
            assertEquals("Ada", api.delete<User>(RequestTarget("/users/1")).value().name)
            assertEquals("Grace", api.post<NewUser, User>(RequestTarget("/users"), NewUser("Grace")).value().name)
            assertEquals("Edsger", api.put<NewUser, User>(RequestTarget("/users/2"), NewUser("Edsger")).value().name)
            assertEquals("Barbara", api.patch<NewUser, User>(RequestTarget("/users/2"), NewUser("Barbara")).value().name)
            assertEquals(
                listOf("GET /users/1", "DELETE /users/1", "POST /users", "PUT /users/2", "PATCH /users/2"),
                asked.map {
                    it.substringBefore(" HTTP")
                },
            )
            assertEquals(5, signed, "each carried the origin's token")
            assertIs<NoCodecFor>(assertIs<HttpResult.NotSent>(api.get<Plain>(RequestTarget("/users/1"))).why)
        }

    /** What [call] told its follower: its states without repeats, from the first to the last. */
    private suspend fun told(call: suspend (CallTracking) -> HttpResult<*>): List<CallState> {
        val states = ArrayList<CallState>()
        call(CallTracking.Default.onState { _, state -> states.add(state) }).let { }
        return states
    }

    @Test
    fun everyVerbTellsItsFollowerWhatTheCallDoes() =
        runTest {
            val api = api()
            val origin = api.client.at(Origin.Http("users.test")).withCodec(JsonCodec(Json))
            val here = RequestTarget("/users/2")
            val alan = NewUser("Alan")
            val verbs: Map<String, suspend (CallTracking) -> HttpResult<User>> =
                mapOf(
                    "get text" to { api.get("$users/1", it) },
                    "get" to { api.get(Url("$users/1"), it) },
                    "post text" to { api.post(users, alan, it) },
                    "post" to { api.post(Url(users), alan, it) },
                    "put text" to { api.put("$users/2", alan, it) },
                    "put" to { api.put(Url("$users/2"), alan, it) },
                    "send" to { api.send(HttpRequest.of(Method.Delete, "$users/1"), it) },
                    "origin get" to { origin.get(here, it) },
                    "origin delete" to { origin.delete(here, it) },
                    "origin post" to { origin.post(here, alan, it) },
                    "origin put" to { origin.put(here, alan, it) },
                    "origin patch" to { origin.patch(here, alan, it) },
                )
            for ((name, verb) in verbs) {
                val states = told(verb)
                assertIs<CallState.Queued>(states.first(), name)
                assertEquals(Status(200), assertIs<CallState.Ended.Completed>(states.last(), name).status, name)
                assertEquals(1, states.count { it is CallState.Ended }, name)
            }
        }

    @Test
    fun aCallThatCannotBeSentIsOverForItsFollowerToo() =
        runTest {
            val api = api()
            val origin = api.client.at(Origin.Http("users.test")).withCodec(JsonCodec(Json))
            val here = RequestTarget("/users")
            val calls: List<suspend (CallTracking) -> HttpResult<*>> =
                listOf(
                    { api.get<Plain>("$users/1", it) },
                    { api.post<Plain, User>(users, Plain("x"), it) },
                    { origin.get<Plain>(here, it) },
                    { origin.post<Plain, User>(here, Plain("x"), it) },
                )
            for (call in calls) assertIs<NoCodecFor>(assertIs<CallState.Ended.Failed>(told(call).last()).why)
            assertTrue(asked.isEmpty(), "$asked")
        }

    class Broken : RuntimeException()

    /** A type whose serializer is the application's and throws. */
    @Serializable(Throwing::class)
    class Unwritable

    object Throwing : KSerializer<Unwritable> {
        override val descriptor = PrimitiveSerialDescriptor("Unwritable", PrimitiveKind.STRING)

        override fun serialize(
            encoder: Encoder,
            value: Unwritable,
        ): Unit = throw Broken()

        override fun deserialize(decoder: Decoder): Unwritable = throw Broken()
    }

    /** Runs each attempt [times]; with 0 it answers by itself. */
    private class Runs(
        private val times: Int,
    ) : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            var last: CallResult<R> = CallResult.failed(End.WeFinished)
            repeat(times) { last = attempt.run() }
            return last
        }
    }

    /** The one end among [states], which is the last of them. */
    private fun endOf(states: List<CallState>): CallState {
        assertEquals(1, states.count { it is CallState.Ended }, "$states")
        return assertIs<CallState.Ended>(states.last(), "$states")
    }

    @Test
    fun anEncoderThatThrowsEndsTheCallForItsFollowerOnce() =
        runTest {
            val api = api()
            val origin = api.client.at(Origin.Http("users.test")).withCodec(JsonCodec(Json))
            val calls: List<suspend (CallTracking) -> HttpResult<*>> =
                listOf(
                    { api.post<Unwritable, User>(users, Unwritable(), it) },
                    { origin.post<Unwritable, User>(RequestTarget("/users"), Unwritable(), it) },
                )
            for (call in calls) {
                val states = ArrayList<CallState>()
                val thrown = assertFails { call(CallTracking.Default.onState { _, state -> states.add(state) }) }
                assertEquals("$thrown", "${assertIs<CallState.Ended.Threw>(endOf(states)).error}", "what the caller gets")
            }
            assertTrue(asked.isEmpty(), "$asked")
        }

    @Test
    fun aCallerCancelledBeforeTheCallIsSentEndsItForItsFollowerOnce() =
        runTest {
            val api = api()
            val origin = api.client.at(Origin.Http("users.test")).withCodec(JsonCodec(Json))
            val calls: List<suspend (CallTracking) -> HttpResult<*>> =
                listOf(
                    { api.get<User>("$users/1", it) },
                    { api.post<NewUser, User>(users, NewUser("Ada"), it) },
                    { origin.get<User>(RequestTarget("/users/1"), it) },
                    { origin.post<NewUser, User>(RequestTarget("/users"), NewUser("Ada"), it) },
                )
            for (call in calls) {
                val states = ArrayList<CallState>()
                assertFailsWith<CancellationException> {
                    coroutineScope {
                        cancel()
                        call(CallTracking.Default.onState { _, state -> states.add(state) }).let { }
                    }
                }
                assertIs<CallState.Ended.Cancelled>(endOf(states))
            }
            assertTrue(asked.isEmpty(), "$asked")
        }

    @Test
    fun aCallAnInterceptorAnswersOrRepeatsEndsForItsFollowerOnce() =
        runTest {
            val at = api().client.at(Origin.Http("users.test"))
            val here = RequestTarget("/users")
            for (times in 0..3) {
                asked.clear()
                val origin = at.intercept(Runs(times)).withCodec(JsonCodec(Json))
                val end = endOf(told { origin.put<NewUser, User>(here, NewUser("Ada"), it) })
                assertEquals(times, asked.size, "$asked")
                if (times == 0) assertIs<CallState.Ended.Failed>(end) else assertIs<CallState.Ended.Completed>(end)
            }
        }

    @Test
    fun aSerializerIsLookedUpOncePerType() =
        runTest {
            val api = api()
            repeat(3) { api.get<User>("$users/1").value() }
            api.get<List<User>>(users).value()
            api.get<List<User>>(users).value()
            assertEquals(2, api.codec.lookedUp)
        }

    @Test
    fun aTypeWithoutASerializerIsNotSent() =
        runTest {
            val api = api()
            val read = assertIs<NoCodecFor>(assertIs<HttpResult.NotSent>(api.get<Plain>("$users/1")).why)
            assertTrue(read.type.endsWith("Plain"), read.type)
            assertIs<NoCodecFor>(assertIs<HttpResult.NotSent>(api.post<Plain, User>(users, Plain("x"))).why)
            assertIs<NoCodecFor>(assertIs<HttpResult.NotSent>(api.post<NewUser, List<Plain>>(users, NewUser("x"))).why)
            assertIs<BadUrl>(assertIs<HttpResult.NotSent>(api.get<User>("users.test/1")).why)
            assertTrue(asked.isEmpty(), "$asked")
        }

    @Test
    fun contentThatIsNotTheTypeIsUnreadableWithItsBytes() =
        runTest {
            val bad = assertIs<HttpResult.Unreadable>(api().get<User>("$users/bad"))
            assertIs<Undecodable.WrongFormat>(bad.why)
            assertEquals("""{"nome":1}""", bad.content.decodeToString())
        }
}
