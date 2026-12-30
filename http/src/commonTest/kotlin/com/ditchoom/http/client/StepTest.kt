@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.testkit.MachineHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a step adds to a request's fields, for each run of the attempt, and what a step cannot add. */
class StepTest {
    /** A session whose token a 401 makes old: asks again once with the next one, as an app's token refresh does. */
    private class Session : Interceptor {
        var token = 1

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            val first = attempt.run()
            val why = (first as? CallResult.Failed)?.failure
            if ((why as? AnsweredNo)?.status != Status.Unauthorized) return first
            token++
            return attempt.run()
        }
    }

    private fun MachineHarness.fields(name: String): List<String> =
        written().lines().filter { it.startsWith("$name:", ignoreCase = true) }.map { it.substringAfter(':').trim() }

    @Test
    fun anInterceptorThatRunsTheAttemptAgainSendsWhatTheStepSaysThen() =
        runTest {
            val rig = ClientRig()
            val session = Session()
            val api =
                rig.http
                    .at(PLAIN)
                    .step { fields, _ -> fields.add(FieldNames.Authorization, "Bearer token-${session.token}") }
                    .intercept(session)
            val call = async { api.get(RequestTarget("/me"), Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            runCurrent()
            assertEquals(listOf("Bearer token-1"), link.fields("authorization"))
            link.feed("HTTP/1.1 401 Unauthorized\r\ncontent-length: 0\r\n\r\n")
            runCurrent()
            assertEquals(
                listOf("Bearer token-2"),
                link.fields("authorization"),
                "the second attempt asks the step again, and has one token",
            )
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nme")
            runCurrent()
            assertEquals("me", call.await().success())
            rig.cut()
        }

    @Test
    fun aRequestsOwnStepAddsAContentTypeWithoutContentAndTheNextRequestHasNone() =
        runTest {
            val rig = ClientRig()
            val url = "$PLAIN/x"
            val typed = HttpRequest.of(Method.Get, url).withStep { fields, _ -> fields.add(FieldNames.ContentType, "application/json") }
            val first = async { rig.http.send(typed, Bodies.Discard) }
            runCurrent()
            val link = rig.link(PLAIN)
            runCurrent()
            assertEquals(listOf("application/json"), link.fields("content-type"))
            assertEquals(emptyList(), link.fields("content-length"))
            link.feed("HTTP/1.1 204 No Content\r\n\r\n")
            runCurrent()
            first.await().success()
            val second = async { rig.http.send(HttpRequest.of(Method.Get, url), Bodies.Discard) }
            runCurrent()
            assertEquals(emptyList(), link.fields("content-type"))
            link.feed("HTTP/1.1 204 No Content\r\n\r\n")
            runCurrent()
            second.await().success()
            rig.cut()
        }

    @Test
    fun aCallThatRunsOnceAsksEachStepOnce() =
        runTest {
            val rig = ClientRig()
            val asked = ArrayList<Int>()
            val api =
                rig.http
                    .at(PLAIN)
                    .step { _, _ -> asked.add(1) }
                    .step { _, _ -> asked.add(2) }
            for (i in 1..2) {
                val call = async { api.get(RequestTarget("/x"), Bodies.Discard) }
                runCurrent()
                val link = if (i == 1) rig.link(PLAIN) else rig.net(PLAIN).link
                link.feed("HTTP/1.1 204 No Content\r\n\r\n")
                runCurrent()
                call.await().success()
            }
            assertEquals(listOf(1, 2, 1, 2), asked)
            rig.cut()
        }

    /** A value that is no field value (a token read with its line end), a name that is none, and fields the connection writes itself. */
    @Test
    fun aFieldAStepMayNotAddIsNotSentAndNeverThrown() =
        runTest {
            val rig = ClientRig()
            val bad =
                listOf(
                    FieldNames.Authorization to "Bearer token\n",
                    FieldName("no name") to "x",
                    FieldNames.ContentLength to "5",
                    FieldNames.Host to "other.test",
                    FieldNames.TransferEncoding to "chunked",
                )
            val passes =
                object : Interceptor {
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> = attempt.run()
                }
            for ((name, value) in bad) {
                val stepped = rig.http.at(PLAIN).step { fields, _ -> fields.add(name, value) }
                for (api in listOf(stepped, stepped.intercept(passes))) {
                    val whole = api.get(RequestTarget("/x"), Bodies.Text)
                    assertEquals(name.text, assertIs<FieldNotAllowed>(assertIs<HttpResult.NotSent>(whole).why).name.text)
                    val lent = api.get(RequestTarget("/x")) { }
                    assertEquals(name.text, assertIs<FieldNotAllowed>(assertIs<HttpResult.NotSent>(lent).why).name.text)
                }
            }
            assertEquals(0, rig.net(PLAIN).waiting, "nothing was dialled for them")
            // The exchange they were made on is as good as before.
            val call = async { rig.http.at(PLAIN).get(RequestTarget("/x"), Bodies.Text) }
            runCurrent()
            val link = rig.link(PLAIN)
            runCurrent()
            assertTrue(link.fields("content-length").isEmpty())
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 2\r\n\r\nok")
            runCurrent()
            assertEquals("ok", call.await().success())
            rig.cut()
        }
}
