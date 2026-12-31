package com.ditchoom.http.client

import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.SyntaxKind
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A value given for a segment of the path stays one: `.` and `..` name the directory and the one above it, and no escape changes that (RFC 3986 section 6.2.2.2). */
@OptIn(ExperimentalCoroutinesApi::class)
class DotSegmentTest {
    private suspend fun Origin.asks(build: RequestBuilding.() -> Unit): Outcome<String, Failure> =
        http.call(Origin.GET) { build() }.read(Bodies.Text)

    private fun TestScope.targetOf(build: RequestBuilding.() -> Unit): String {
        val o = Origin()
        val call = async { o.asks(build) }
        runCurrent()
        val link = o.open()
        val target = link.written().substringAfter(' ').substringBefore(' ')
        link.feed(Origin.ok(""))
        runCurrent()
        assertEquals("", call.getCompleted().value())
        return target
    }

    private suspend fun TestScope.assertRefused(
        offset: Int,
        build: RequestBuilding.() -> Unit,
    ) {
        val o = Origin()
        val call = async(SupervisorJob()) { o.asks(build) }
        runCurrent()
        if (!call.isCompleted) call.cancel()
        val refused = assertFailsWith<InvalidSyntax>("the request went out") { call.await() }
        assertEquals(SyntaxKind.RequestTarget, refused.kind)
        assertEquals(offset, refused.offset)
        assertEquals(0, o.net.waiting, "nothing was dialled for it")
    }

    @Test
    fun aDotSegmentGivenAsAValueIsRefused() =
        runTest {
            assertRefused(7) {
                path("/users/")
                segment("..")
            }
            assertRefused(7) {
                path("/users/")
                segment(".")
                path("/posts?all=1")
            }
            assertRefused(7) {
                path("/users/")
                segment(".")
                segment(".")
            }
        }

    @Test
    fun dotsThatAreAPartOfASegmentGoOut() =
        runTest {
            assertEquals(
                "/files/v../.json/...?up=..",
                targetOf {
                    path("/files/v")
                    segment("..")
                    path("/")
                    segment(".")
                    path("json/")
                    segment("...")
                    query("up", "..")
                },
            )
        }
}
