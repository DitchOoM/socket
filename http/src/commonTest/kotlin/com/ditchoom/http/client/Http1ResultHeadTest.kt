package com.ditchoom.http.client

import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.WithHead
import com.ditchoom.http.valueText
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The head HTTP/1.1 keeps for the result types: a failure carries the fields the server sent, a success only when the return type asks. */
class Http1ResultHeadTest {
    private suspend fun answer(
        response: String,
        withHead: Boolean = false,
    ): HttpResult<*> =
        kotlinx.coroutines.coroutineScope {
            val o = Origin()
            val call =
                async {
                    val ex = o.http.begin(Origin.GET)
                    ex.path("/x")
                    if (withHead) ex.readResultWithHead(Bodies.Text) else ex.readResult(Bodies.Text)
                }
            runCurrent()
            o.open().feed(response)
            runCurrent()
            call.await()
        }

    private fun com.ditchoom.http.api.HttpFailed.field(name: String): String {
        val fields = head.fields
        for (i in 0 until fields.size) if (fields.name(i).text.equals(name, ignoreCase = true)) return fields.valueText(i)
        throw AssertionError("no $name in ${head.fields.size} fields")
    }

    @Test
    fun aRedirectNotFollowedKeepsItsLocation() =
        runTest {
            val moved = answer("HTTP/1.1 303 See Other\r\nlocation: /elsewhere\r\ncontent-length: 0\r\n\r\n")
            assertIs<HttpResult.Redirection.NotFollowed>(moved)
            assertEquals("/elsewhere", moved.location)
            assertEquals("/elsewhere", moved.field("location"))
        }

    @Test
    fun a401KeepsItsChallenges() =
        runTest {
            val denied = answer("HTTP/1.1 401 Unauthorized\r\nwww-authenticate: Bearer realm=\"x\"\r\ncontent-length: 0\r\n\r\n")
            assertIs<HttpResult.ClientError.Unauthorized>(denied)
            assertEquals(listOf("Bearer realm=\"x\""), denied.challenges)
        }

    @Test
    fun a405KeepsItsAllowedMethods() =
        runTest {
            val no = answer("HTTP/1.1 405 Method Not Allowed\r\nallow: GET, HEAD\r\ncontent-length: 0\r\n\r\n")
            assertIs<HttpResult.ClientError.MethodNotAllowed>(no)
            assertEquals(listOf(Method.Get, Method.Head), no.allowed)
        }

    @Test
    fun a413KeepsItsRetryAfter() =
        runTest {
            val big = answer("HTTP/1.1 413 Content Too Large\r\nretry-after: 120\r\ncontent-length: 0\r\n\r\n")
            assertIs<HttpResult.ClientError.ContentTooLarge>(big)
            assertEquals("120", big.field("retry-after"))
        }

    @Test
    fun aSuccessHoldsItsFieldsOnlyWhenTheReturnTypeAsksForTheHead() =
        runTest {
            val plain = answer("HTTP/1.1 200 OK\r\nx-served-by: b\r\ncontent-length: 2\r\n\r\nhi")
            assertIs<HttpResult.Success<*>>(plain)
            assertEquals("hi", plain.value)
            val headed = answer("HTTP/1.1 200 OK\r\nx-served-by: b\r\ncontent-length: 2\r\n\r\nhi", withHead = true)
            assertIs<HttpResult.Success<*>>(headed)
            val value = assertIs<WithHead<*>>(headed.value)
            val fields = value.head.fields
            var found = ""
            for (i in 0 until fields.size) if (fields.name(i).text == "x-served-by") found = fields.valueText(i)
            assertEquals("b", found)
            assertSame(value.head.status, value.head.status)
        }
}
