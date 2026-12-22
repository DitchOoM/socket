package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.http.FieldList
import com.ditchoom.http.Fragment
import com.ditchoom.http.Method
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RedirectContent
import com.ditchoom.http.RedirectFollower
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.Redirects
import com.ditchoom.http.Url
import com.ditchoom.http.valueText
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The redirect follower over the pooled HTTP/1.1 client, on a scripted link: the head of a non-2xx answer reaches it, and the next request rides the same connection. */
class Http1RedirectTest {
    private fun follower(o: Origin): RedirectFollower {
        val hop = Http1RedirectHop(o.http)
        return RedirectFollower({ Outcome.ok(hop) }, BufferFactory.Default, o.http.clock, Redirects.Default)
    }

    private fun fields(vararg pairs: Pair<String, String>): FieldList {
        val list = FieldList(BufferFactory.Default)
        for ((n, v) in pairs) list.add(FieldName(n), v)
        return list
    }

    private fun moved(
        status: Int,
        location: String,
        body: String = "",
    ) = "HTTP/1.1 $status Moved\r\nlocation: $location\r\ncontent-length: ${body.length}\r\n\r\n$body"

    @Test
    fun aRedirectWithABodyIsFollowedOnTheSameConnection() =
        runTest {
            val o = Origin()
            val call =
                async {
                    follower(o).send(
                        RedirectRequest(Method.Get, Url("http://example.test/old"), fields("accept" to "text/plain"), RedirectContent.None),
                        Redirects.Default,
                        Fragment.None,
                    )
                }
            runCurrent()
            val link = o.open()
            assertEquals("GET /old HTTP/1.1", link.requestLine())
            link.feed(moved(302, "/new", "moved to /new"))
            runCurrent()
            assertEquals("GET /new HTTP/1.1", link.requestLine())
            link.feed(Origin.ok("arrived", "x-served-by: new"))
            runCurrent()
            val reply = call.await().fold(ok = { it }, no = { throw AssertionError("failed: $it") })
            assertEquals(200, reply.head.status.code)
            assertEquals("new", reply.head.fields.valueOf("x-served-by"))
            assertEquals(1, assertIs<RedirectChain.Followed>(reply.chain).hops.size)
            assertEquals("arrived", textOf(reply))
            reply.close()
            assertEquals(0L, o.held())
        }

    @Test
    fun aPost307KeepsItsContentAndSendsItAgain() =
        runTest {
            val o = Origin()
            val content = "payload".toReadBuffer()
            val call =
                async {
                    follower(o).send(
                        RedirectRequest(
                            Method.Post,
                            Url("http://example.test/old"),
                            fields("content-type" to "text/plain"),
                            RedirectContent.Again(content),
                        ),
                        Redirects.Default,
                        Fragment.None,
                    )
                }
            runCurrent()
            val link = o.open()
            val first = link.written()
            assertTrue(first.startsWith("POST /old HTTP/1.1"), first)
            assertTrue(first.endsWith("payload"), first)
            link.feed(moved(307, "/new"))
            runCurrent()
            val second = link.written()
            assertTrue(second.startsWith("POST /new HTTP/1.1"), second)
            assertTrue(second.contains("content-type: text/plain"), second)
            assertTrue(second.endsWith("payload"), second)
            link.feed(Origin.ok("done"))
            runCurrent()
            val reply = call.await().fold(ok = { it }, no = { throw AssertionError("failed: $it") })
            assertEquals(200, reply.head.status.code)
            reply.close()
        }

    @Test
    fun aRedirectTheCallerMustHandleKeepsItsHeadAndContent() =
        runTest {
            val o = Origin()
            val call =
                async {
                    follower(o).send(
                        RedirectRequest(Method.Get, Url("http://example.test/old"), fields(), RedirectContent.None),
                        Redirects.Off,
                        Fragment.None,
                    )
                }
            runCurrent()
            val link = o.open()
            assertEquals("GET /old HTTP/1.1", link.requestLine())
            link.feed(moved(302, "/new", "see /new"))
            runCurrent()
            val reply = call.await().fold(ok = { it }, no = { throw AssertionError("failed: $it") })
            assertEquals(302, reply.head.status.code)
            assertEquals("/new", reply.head.fields.valueOf("location"))
            assertEquals("see /new", textOf(reply))
            reply.close()
            assertEquals(0L, o.held())
        }

    @Test
    fun aClientErrorAnswerCarriesItsFieldsToo() =
        runTest {
            val o = Origin()
            val call =
                async {
                    follower(o).send(
                        RedirectRequest(Method.Get, Url("http://example.test/x"), fields(), RedirectContent.None),
                        Redirects.Default,
                        Fragment.None,
                    )
                }
            runCurrent()
            val link = o.open()
            assertEquals("GET /x HTTP/1.1", link.requestLine())
            link.feed("HTTP/1.1 404 Not Found\r\nx-reason: gone\r\ncontent-length: 4\r\n\r\ngone")
            runCurrent()
            val reply = call.await().fold(ok = { it }, no = { throw AssertionError("failed: $it") })
            assertEquals(404, reply.head.status.code)
            assertEquals("gone", reply.head.fields.valueOf("x-reason"))
            assertEquals("gone", textOf(reply))
            reply.close()
        }

    private fun textOf(reply: RedirectReply): String =
        when (val content = (reply as Http1Reply).content) {
            is Http1Content.Whole -> content.bytes.readText(content.bytes.remaining())
            is Http1Content.Kept -> content.evidence.decodeToString()
        }

    private fun com.ditchoom.sansio.Fields.valueOf(name: String): String? {
        for (i in 0 until size) if (name(i).text.equals(name, ignoreCase = true)) return valueText(i)
        return null
    }
}
