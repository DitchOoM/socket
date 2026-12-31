@file:OptIn(ExperimentalHttpApi::class, InternalHttpApi::class)

package com.ditchoom.http.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.textOr
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which request that arrived in 0-RTT runs at once, and which waits for the handshake: decided from the head alone. */
class EarlyRequestsTest {
    private fun head(
        method: Method,
        target: String = "/x",
        vararg fields: Pair<String, String>,
    ): RequestHead {
        val list = FieldList(BufferFactory.managed())
        for ((name, value) in fields) list.add(FieldName(name), value)
        return RequestHead(method, RequestTarget(target), HttpVersion.Http3, list)
    }

    @Test
    fun safeMethodsRunAtOnceAndEveryOtherMethodWaits() {
        val runNow = setOf(Method.Get, Method.Head, Method.Options)
        val methods = Method.Registered.filter { it != Method.Connect } + Method("PURGE")
        for (method in methods) {
            val expected = if (method in runNow) EarlyAnswer.RunNow else EarlyAnswer.Wait
            assertEquals(expected, EarlyRequests.SafeMethods.answer(head(method)), method.token)
        }
    }

    @Test
    fun traceIsSafeByRfcButWaitsHere() {
        assertEquals(EarlyAnswer.Wait, EarlyRequests.SafeMethods.answer(head(Method.Trace)))
    }

    @Test
    fun aRuleOfTheAppsOwnDecidesFromTheHeadInBothDirections() {
        val early =
            EarlyRequests.of { head ->
                when {
                    head.target.text == "/logout" -> EarlyAnswer.Wait
                    head.fields.textOr(FieldName("idempotency-key"), "") != "" -> EarlyAnswer.RunNow
                    else -> EarlyRequests.SafeMethods.answer(head)
                }
            }
        assertEquals(EarlyAnswer.Wait, early.answer(head(Method.Get, "/logout")), "a safe method the app holds back")
        assertEquals(
            EarlyAnswer.RunNow,
            early.answer(head(Method.Post, "/pay", "idempotency-key" to "k1")),
            "an unsafe one the app lets run",
        )
        assertEquals(EarlyAnswer.RunNow, early.answer(head(Method.Get)), "the rest as SafeMethods says")
        assertEquals(EarlyAnswer.Wait, early.answer(head(Method.Put)), "the rest as SafeMethods says")
    }
}
