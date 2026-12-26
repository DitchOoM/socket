package com.ditchoom.http.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A content type that says nothing is no field: the head names a Content-Type only when there is a type to name. */
@OptIn(ExperimentalCoroutinesApi::class)
class EmptyContentTypeTest {
    /** Runs one POST whose content says [contentType] and hands its head to [check], inside the test: on Node `runTest` returns before it ran. */
    private fun withHeadOf(
        contentType: String,
        check: (String) -> Unit,
    ) = runTest {
        val o = Origin()
        val call =
            async {
                val ex = o.http.begin(Origin.POST)
                ex.path("/x")
                ex.body(Bodies.text(contentType), "hello")
                BuiltRequest(ex).read(Bodies.Text)
            }
        runCurrent()
        val link = o.open()
        runCurrent()
        val head = link.written()
        link.feed("HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")
        runCurrent()
        call.await()
        check(head)
    }

    @Test
    fun anEmptyTypeSendsNoField() =
        withHeadOf("") { head ->
            assertTrue(head.startsWith("POST /x"), head)
            assertFalse(head.contains("content-type", ignoreCase = true), head)
            assertTrue(head.contains("content-length: 5", ignoreCase = true), head)
        }

    @Test
    fun aTypeIsSent() =
        withHeadOf("text/plain") { head ->
            assertTrue(head.contains("content-type: text/plain", ignoreCase = true), head)
        }
}
