@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.FieldNames
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.client.ClientRig.Companion.PLAIN
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What a request says of the client that sends it: the library's name, the app's text, or nothing; never two. */
class UserAgentTest {
    private suspend fun kotlinx.coroutines.test.TestScope.said(
        chosen: UserAgent,
        call: suspend HttpClient.() -> Unit,
    ): List<String> {
        val rig = ClientRig { it.withUserAgent(chosen) }
        val one = async { rig.http.call() }
        runCurrent()
        val link = rig.link(PLAIN)
        runCurrent()
        val sent =
            link
                .written()
                .lines()
                .filter { it.startsWith("user-agent:", ignoreCase = true) }
                .map { it.substringAfter(':').trim() }
        link.feed("HTTP/1.1 204 No Content\r\n\r\n")
        runCurrent()
        one.await()
        rig.cut()
        return sent
    }

    @Test
    fun eachChoiceIsWhatTheRequestSays() =
        runTest {
            val get: suspend HttpClient.() -> Unit = { get("$PLAIN/x", Bodies.Discard).success() }
            assertEquals(UserAgent.Library, HttpSettings.Default.userAgent)
            assertEquals(listOf("ditchoom-http"), said(UserAgent.Library, get))
            assertEquals(listOf("Shop/3.1"), said(UserAgent.Text("Shop/3.1"), get))
            assertEquals(emptyList(), said(UserAgent.None, get))
        }

    @Test
    fun aRequestOrAStepThatSaysItItselfIsTheOnlyOne() =
        runTest {
            val request = HttpRequest.of(Method.Get, "$PLAIN/x").withField(FieldNames.UserAgent, "mine")
            assertEquals(listOf("mine"), said(UserAgent.Library) { send(request, Bodies.Discard).success() })
            assertEquals(
                listOf("a step's"),
                said(UserAgent.Library) {
                    at(PLAIN)
                        .step {
                            fields,
                            _,
                            ->
                            fields.add(FieldNames.UserAgent, "a step's")
                        }.get(RequestTarget("/x"), Bodies.Discard)
                        .success()
                },
            )
        }

    @Test
    fun aTextThatIsNoFieldValueIsRefusedWhereItIsMade() {
        for (text in listOf("Shop\r\nX: y", " Shop", "Shop ")) assertFailsWith<InvalidSyntax>(text) { UserAgent.Text(text) }.let { }
    }
}
