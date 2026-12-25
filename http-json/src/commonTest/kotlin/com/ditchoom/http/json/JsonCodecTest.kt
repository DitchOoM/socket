@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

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
import com.ditchoom.http.Undecodable
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.CodecHttp
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.testkit.httpClient
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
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
                    .bindTcp(BindTo.anyAddress(Port(80)), net.config()) {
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
