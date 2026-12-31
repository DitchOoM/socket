package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Every row of the redirect table (RFC 9110 section 15.4, the Fetch standard's HTTP-redirect fetch), on scripted servers, in order. */
class RedirectFollowerTest {
    private fun follower(
        rig: Rig,
        policy: Redirects = Redirects.Default,
        clock: Clock = RecordingClock(),
    ) = RedirectFollower(rig.hops, BufferFactory.Default, clock, policy)

    private suspend fun RedirectFollower.reply(
        request: RedirectRequest,
        policy: Redirects? = null,
        fragment: Fragment = Fragment.None,
    ): RedirectReply {
        val outcome = if (policy == null) send(request, fragment = fragment) else send(request, policy, fragment)
        return outcome.fold(ok = { it }, no = { fail("failed: $it") })
    }

    private suspend fun RedirectFollower.failure(
        request: RedirectRequest,
        policy: Redirects = Redirects.Default,
    ): CallFailed = send(request, policy).fold(ok = { fail("answered ${it.head}") }, no = { it })

    private fun following(hops: Int): Redirects = assertIs<Redirects.Follow.Made.Ok>(Redirects.Follow.of(hops)).follow

    private fun fail(text: String): Nothing = throw AssertionError(text)

    // ── no redirect, no cost ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun anAnswerThatIsNoRedirectIsTheHopsOwnReplyUntouched() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/x", ok())
            val reply = follower(rig).reply(get("http://a.test/x"))
            assertSame(rig.replies.single(), reply)
            assertSame(RedirectChain.None, reply.chain)
            reply.close()
            rig.assertAllClosedOnce()
        }

    @Test
    fun aFailureOfTheFirstHopPassesUnchanged() =
        runTest {
            val rig = Rig()
            val lost = End.Lost(com.ditchoom.outcome.LossKind.Other)
            rig.on("http://a.test/x", Script.Fail(lost))
            assertSame(lost, assertIs<ResponseLost.ConnectionEnded>(follower(rig).failure(get("http://a.test/x"))).end)
        }

    // ── the method table ──────────────────────────────────────────────────────────────────────────────────────

    private suspend fun methodAfter(
        status: Int,
        method: Method,
        content: RedirectContent,
    ): Pair<Sent, RedirectReply> {
        val rig = Rig()
        rig.on("http://a.test/old", redirect(status, "/new"))
        rig.on("http://a.test/new", ok())
        val request =
            RedirectRequest(method, Url("http://a.test/old"), fields("Content-Type" to "text/plain", "Content-Length" to "7"), content)
        val reply = follower(rig).reply(request)
        assertEquals(2, rig.sent.size)
        reply.close()
        rig.assertAllClosedOnce()
        return rig.sent[1] to reply
    }

    @Test
    fun threeOhOneAndThreeOhTwoChangePostToGetAndDropItsContent() =
        runTest {
            for (status in listOf(301, 302)) {
                val (second, reply) = methodAfter(status, Method.Post, repeatable())
                assertEquals(Method.Get, second.method, "$status")
                assertSame(RedirectContent.None, second.content)
                assertTrue(second.fieldsSeen.none { it.first.equals("content-type", true) || it.first.equals("content-length", true) })
                assertEquals(Url("http://a.test/new"), second.url)
                assertEquals(1, (reply.chain as RedirectChain.Followed).hops.size)
            }
        }

    @Test
    fun threeOhOneAndThreeOhTwoKeepEveryOtherMethodAndItsRepeatableContent() =
        runTest {
            for (status in listOf(301, 302)) {
                for (method in listOf(Method.Put, Method.Delete, Method.Get, Method.Head)) {
                    val content = if (method == Method.Put) repeatable() else RedirectContent.None
                    val (second, _) = methodAfter(status, method, content)
                    assertEquals(method, second.method, "$status $method")
                    if (method == Method.Put) {
                        assertSame(content, second.content)
                        assertTrue(second.fieldsSeen.any { it.first.equals("content-type", true) })
                    }
                }
            }
        }

    @Test
    fun threeOhThreeChangesEveryMethodButGetAndHeadToGet() =
        runTest {
            for (method in listOf(Method.Post, Method.Put, Method.Delete, Method("PATCH"))) {
                val (second, _) = methodAfter(303, method, repeatable())
                assertEquals(Method.Get, second.method, "$method")
                assertSame(RedirectContent.None, second.content)
            }
            assertEquals(Method.Get, methodAfter(303, Method.Get, RedirectContent.None).first.method)
            assertEquals(Method.Head, methodAfter(303, Method.Head, RedirectContent.None).first.method)
        }

    @Test
    fun threeOhSevenAndThreeOhEightKeepTheMethodAndSendTheContentAgain() =
        runTest {
            for (status in listOf(307, 308)) {
                for (method in listOf(Method.Post, Method.Put, Method.Delete)) {
                    val content = repeatable()
                    val (second, _) = methodAfter(status, method, content)
                    assertEquals(method, second.method, "$status $method")
                    assertSame(content, second.content)
                    assertTrue(second.fieldsSeen.any { it.first.equals("content-length", true) })
                }
            }
        }

    @Test
    fun aContentThatCannotBeSentAgainGivesTheCallerTheRedirectWhereTheRulesNeedIt() =
        runTest {
            for (status in listOf(307, 308)) {
                val rig = Rig()
                rig.on("http://a.test/old", redirect(status, "/new"))
                val reply = follower(rig).reply(post("http://a.test/old", RedirectContent.Once))
                assertEquals(Status(status), reply.head.status)
                val chain = assertIs<RedirectChain.Stopped>(reply.chain)
                assertSame(NotFollowed.ContentNotRepeatable, chain.why)
                assertEquals(1, rig.sent.size)
                reply.close()
                rig.assertAllClosedOnce()
            }
            // 301 after a POST sends no content again: followed.
            val rig = Rig()
            rig.on("http://a.test/old", redirect(301, "/new"))
            rig.on("http://a.test/new", ok())
            assertEquals(Status(200), follower(rig).reply(post("http://a.test/old", RedirectContent.Once)).head.status)
        }

    @Test
    fun threeHundredAndThreeOhFourAreNotAutomaticRedirects() =
        runTest {
            for (status in listOf(300, 304, 305, 306, 309)) {
                val rig = Rig()
                rig.on("http://a.test/old", redirect(status, "/new"))
                val reply = follower(rig).reply(get("http://a.test/old"))
                assertEquals(Status(status), reply.head.status)
                assertSame(NotFollowed.NotAutomatic, assertIs<RedirectChain.Stopped>(reply.chain).why)
                assertEquals(1, rig.sent.size)
                reply.close()
                rig.assertAllClosedOnce()
            }
        }

    // ── Location ──────────────────────────────────────────────────────────────────────────────────────────────

    private suspend fun resolvedFrom(
        base: String,
        location: String,
    ): Url {
        val rig = Rig()
        rig.otherwise = ok()
        rig.on(base, redirect(302, location))
        follower(rig).reply(get(base)).close()
        return rig.sent[1].url
    }

    @Test
    fun aRelativeLocationIsResolvedAgainstTheRequestUrlPerRfc3986Section5() =
        runTest {
            val base = "http://a.test/b/c/d;p?q=1"
            val table =
                mapOf(
                    "g" to "http://a.test/b/c/g",
                    "./g" to "http://a.test/b/c/g",
                    "g/" to "http://a.test/b/c/g/",
                    "/g" to "http://a.test/g",
                    "//g.test/x" to "http://g.test/x",
                    "?y" to "http://a.test/b/c/d;p?y",
                    "g?y" to "http://a.test/b/c/g?y",
                    "." to "http://a.test/b/c/",
                    "./" to "http://a.test/b/c/",
                    ".." to "http://a.test/b/",
                    "../" to "http://a.test/b/",
                    "../g" to "http://a.test/b/g",
                    "../.." to "http://a.test/",
                    "../../g" to "http://a.test/g",
                    "../../../g" to "http://a.test/g",
                    "/./g" to "http://a.test/g",
                    "/../g" to "http://a.test/g",
                    "g." to "http://a.test/b/c/g.",
                    ".g" to "http://a.test/b/c/.g",
                    "g.." to "http://a.test/b/c/g..",
                    "..g" to "http://a.test/b/c/..g",
                    "./../g" to "http://a.test/b/g",
                    "./g/." to "http://a.test/b/c/g/",
                    "g/./h" to "http://a.test/b/c/g/h",
                    "g/../h" to "http://a.test/b/c/h",
                    "g;x=1/./y" to "http://a.test/b/c/g;x=1/y",
                    "g;x=1/../y" to "http://a.test/b/c/y",
                    "https://s.test/z" to "https://s.test/z",
                    "HTTPS://S.test:8443/z" to "https://s.test:8443/z",
                )
            for ((location, expected) in table) {
                val url = resolvedFrom(base, location)
                assertEquals(Url(expected), url, "Location: '$location'")
            }
        }

    @Test
    fun theFragmentOfTheRequestIsInheritedAndTheLocationsOwnWins() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, "/b"))
            rig.on("http://a.test/b", redirect(302, "/c#own"))
            rig.on("http://a.test/c", redirect(302, "/d"))
            rig.on("http://a.test/d", ok())
            val reply = follower(rig).reply(get("http://a.test/a"), fragment = Fragment.Present("start"))
            val hops = (reply.chain as RedirectChain.Followed).hops
            assertEquals(listOf(Fragment.Present("start"), Fragment.Present("own"), Fragment.Present("own")), hops.map { it.fragment })
            assertEquals(Url("http://a.test/d"), hops.last().to)
            reply.close()
        }

    @Test
    fun aLocationThatIsNoHttpUrlGivesTheCallerTheRedirect() =
        runTest {
            val refused =
                listOf(
                    "ftp://a.test/x",
                    "javascript:alert(1)",
                    "file:///etc/passwd",
                    "http://user:pw@b.test/x",
                    "https://user@b.test/x",
                    "http://b.test:99999/x",
                    "http://b..test/x",
                    "/with space",
                    "http:///nohost",
                    "data:text/plain,hi",
                )
            for (location in refused) {
                val rig = Rig()
                rig.on("http://a.test/old", redirect(302, location))
                val reply = follower(rig).reply(get("http://a.test/old"))
                assertEquals(Status(302), reply.head.status, location)
                assertSame(NotFollowed.LocationRefused, assertIs<RedirectChain.Stopped>(reply.chain).why, location)
                assertEquals(1, rig.sent.size, location)
                reply.close()
                rig.assertAllClosedOnce()
            }
        }

    @Test
    fun noLocationOrTwoOfThemGivesTheCallerTheRedirect() =
        runTest {
            val none = Script.Answer(302)
            val two = Script.Answer(302, fields = listOf("Location" to "/a", "Location" to "/b"))
            for (script in listOf(none, two)) {
                val rig = Rig()
                rig.on("http://a.test/old", script)
                val reply = follower(rig).reply(get("http://a.test/old"))
                assertSame(NotFollowed.NoUsableLocation, assertIs<RedirectChain.Stopped>(reply.chain).why)
                reply.close()
                rig.assertAllClosedOnce()
            }
        }

    // ── origins, credentials, schemes ─────────────────────────────────────────────────────────────────────────

    private val secrets =
        arrayOf(
            "Authorization" to "Bearer t",
            "Cookie" to "s=1",
            "Cookie2" to "$" + "Version=1",
            "Proxy-Authorization" to "Basic x",
            "Accept" to "text/plain",
            "Accept-Encoding" to "gzip",
            "X-Trace" to "7",
            "Host" to "a.test",
        )

    @Test
    fun toAnotherOriginItFollowsWithTheHarmlessFieldsAloneAndSaysWhichStayedBehind() =
        runTest {
            for (to in listOf("https://b.test/x", "http://a.test:8080/x", "http://b.test/x")) {
                val rig = Rig()
                rig.on("http://a.test/old", redirect(307, to))
                rig.on(to, ok())
                val told = ArrayList<Pair<Origin, List<String>>>()
                RedirectFollower(rig.hops, BufferFactory.Default, RecordingClock(), Redirects.Default) { at, names ->
                    told.add(
                        at to names.map { it.text },
                    )
                }.reply(get("http://a.test/old", *secrets))
                    .close()
                val second = rig.sent[1].fieldsSeen.map { it.first.lowercase() }
                assertEquals(listOf("accept", "accept-encoding"), second, to)
                assertEquals(1, told.size, to)
                assertEquals(
                    listOf("authorization", "cookie", "cookie2", "proxy-authorization", "x-trace"),
                    told[0].second.map { it.lowercase() },
                    "$to: Host is the connection's own and not told",
                )
                assertEquals(listOf(Origin(to.substringBefore("/x")).let { it }), rig.dialed.drop(1), to)
            }
        }

    @Test
    fun aFieldNamedForOtherOriginsGoesThereAndToTheNextOne() =
        runTest {
            val rig = Rig()
            rig.on("https://a.test/1", redirect(307, "https://b.test/2"))
            rig.on("https://b.test/2", redirect(307, "https://c.test/3"))
            rig.on("https://c.test/3", ok())
            val policy = (Redirects.Default as Redirects.Follow).withFieldsAcrossOrigins(listOf(FieldName("X-Trace")))
            follower(rig, policy).reply(get("https://a.test/1", *secrets)).close()
            for (hop in 1..2) {
                assertEquals(
                    listOf("accept", "accept-encoding", "x-trace"),
                    rig.sent[hop].fieldsSeen.map { it.first.lowercase() },
                )
            }
        }

    @Test
    fun toTheSameOriginTheCallersCredentialsStayAndTheHostGoes() =
        runTest {
            val rig = Rig()
            rig.on("https://a.test/old", redirect(302, "/new"))
            rig.on("https://a.test/new", ok())
            follower(rig).reply(get("https://a.test/old", *secrets)).close()
            assertEquals(
                listOf("authorization", "cookie", "cookie2", "proxy-authorization", "accept", "accept-encoding", "x-trace"),
                rig.sent[1].fieldsSeen.map { it.first.lowercase() },
            )
        }

    @Test
    fun aCredentialIsNotSentBackToTheFirstOriginEitherAfterALeave() =
        runTest {
            // a -> b -> a: the hop back is cross-origin too, and the credentials went at the first leave.
            val rig = Rig()
            rig.on("https://a.test/1", redirect(307, "https://b.test/2"))
            rig.on("https://b.test/2", redirect(307, "https://a.test/3"))
            rig.on("https://a.test/3", ok())
            follower(rig).reply(get("https://a.test/1", "Authorization" to "Bearer t")).close()
            assertTrue(rig.sent.drop(1).all { s -> s.fieldsSeen.none { it.first.equals("authorization", true) } })
        }

    @Test
    fun httpsToHttpIsNotFollowedAndHttpToHttpsIs() =
        runTest {
            val rig = Rig()
            rig.on("https://a.test/old", redirect(301, "http://a.test/new"))
            val reply = follower(rig).reply(get("https://a.test/old"))
            assertEquals(Status(301), reply.head.status)
            assertSame(NotFollowed.ToCleartext, assertIs<RedirectChain.Stopped>(reply.chain).why)
            assertEquals(1, rig.sent.size)
            reply.close()
            rig.assertAllClosedOnce()

            val up = Rig()
            up.on("http://a.test/old", redirect(301, "https://a.test/new"))
            up.on("https://a.test/new", ok())
            assertEquals(Status(200), follower(up).reply(get("http://a.test/old")).head.status)
        }

    @Test
    fun aSchemeRelativeLocationKeepsTheSchemeSoHttpsNeverDowngrades() =
        runTest {
            val rig = Rig()
            rig.on("https://a.test/old", redirect(302, "//b.test/new"))
            rig.on("https://b.test/new", ok())
            assertEquals(Status(200), follower(rig).reply(get("https://a.test/old")).head.status)
        }

    // ── limits, loops ─────────────────────────────────────────────────────────────────────────────────────────

    private fun chain(
        rig: Rig,
        hops: Int,
    ) {
        for (i in 0 until hops) rig.on("http://a.test/$i", redirect(302, "/${i + 1}"))
        rig.on("http://a.test/$hops", ok())
    }

    @Test
    fun tenRedirectsAreFollowedAndTheEleventhIsATypedFailureThatCarriesTheChain() =
        runTest {
            val ten = Rig()
            chain(ten, 10)
            val reply = follower(ten).reply(get("http://a.test/0"))
            assertEquals(10, (reply.chain as RedirectChain.Followed).hops.size)
            assertEquals(
                Url("http://a.test/10"),
                reply.chain.hops
                    .last()
                    .to,
            )
            reply.close()
            ten.assertAllClosedOnce()

            val eleven = Rig()
            chain(eleven, 11)
            val last = follower(eleven).reply(get("http://a.test/0"))
            val stopped = assertIs<RedirectChain.Stopped>(last.chain)
            assertEquals(10, assertIs<NotFollowed.LimitReached>(stopped.why).limit)
            assertEquals(10, stopped.hops.size)
            assertEquals(Url("http://a.test/10"), stopped.hops.last().to)
            // The answer is the redirect the limit stopped: it points at the 11th.
            assertEquals(Status(302), last.head.status)
            assertEquals("/11", last.head.fields.valueOf("location"))
            assertEquals(11, eleven.sent.size)
            last.close()
            eleven.assertAllClosedOnce()
        }

    @Test
    fun theLimitIsTheCallersAndOffAnswersTheFirstRedirect() =
        runTest {
            val rig = Rig()
            chain(rig, 3)
            val limited = follower(rig).reply(get("http://a.test/0"), following(2))
            assertEquals(2, assertIs<NotFollowed.LimitReached>(assertIs<RedirectChain.Stopped>(limited.chain).why).limit)
            limited.close()
            assertEquals(0, assertIs<Redirects.Follow.Made.OutOfRange>(Redirects.Follow.of(0)).given)
            assertEquals(51, assertIs<Redirects.Follow.Made.OutOfRange>(Redirects.Follow.of(51)).given)
            assertEquals(Redirects.Default, following(Redirects.Follow.DEFAULT_MAX_HOPS))

            val off = Rig()
            chain(off, 3)
            val reply = follower(off, Redirects.Default).reply(get("http://a.test/0"), Redirects.Off)
            assertEquals(Status(302), reply.head.status)
            assertSame(NotFollowed.TurnedOff, assertIs<RedirectChain.Stopped>(reply.chain).why)
            assertEquals(1, off.sent.size)
            reply.close()
            off.assertAllClosedOnce()

            val clientOff = Rig()
            chain(clientOff, 3)
            val kept = follower(clientOff, Redirects.Off).reply(get("http://a.test/0"))
            assertEquals(Status(302), kept.head.status)
            // A request may turn it on again for itself.
            val again = Rig()
            chain(again, 3)
            assertEquals(Status(200), follower(again, Redirects.Off).reply(get("http://a.test/0"), Redirects.Default).head.status)
        }

    @Test
    fun aRedirectBackToARequestAlreadyMadeIsALoopAtOnce() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, "/b"))
            rig.on("http://a.test/b", redirect(302, "/c"))
            rig.on("http://a.test/c", redirect(302, "/a"))
            val loop = follower(rig).reply(get("http://a.test/a"))
            val chain = assertIs<RedirectChain.Stopped>(loop.chain)
            assertSame(NotFollowed.Loop, chain.why)
            assertEquals(2, chain.hops.size)
            assertEquals(3, rig.sent.size)
            // The answer is the redirect that led back: /c points at /a.
            assertEquals("/a", loop.head.fields.valueOf("location"))
            loop.close()
            rig.assertAllClosedOnce()

            val self = Rig()
            self.on("http://a.test/a", redirect(302, "/a"))
            val selfReply = follower(self).reply(get("http://a.test/a"))
            assertSame(NotFollowed.Loop, assertIs<RedirectChain.Stopped>(selfReply.chain).why)
            assertEquals(0, assertIs<RedirectChain.Stopped>(selfReply.chain).hops.size)
            selfReply.close()
            self.assertAllClosedOnce()
        }

    @Test
    fun anEmptyLocationIsTheSameUrlAgainSoALoop() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, ""))
            val reply = follower(rig).reply(get("http://a.test/a"))
            assertSame(NotFollowed.Loop, assertIs<RedirectChain.Stopped>(reply.chain).why)
            reply.close()
        }

    @Test
    fun theSameUrlWithAnotherMethodIsNoLoop() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(303, "/a"), ok(), method = "*")
            val reply = follower(rig).reply(post("http://a.test/a", RedirectContent.None))
            assertEquals(Status(200), reply.head.status)
            assertEquals(listOf(Method.Post, Method.Get), rig.sent.map { it.method })
            reply.close()
        }

    // ── the redirect's own answer and the connection ──────────────────────────────────────────────────────────

    @Test
    fun theRedirectsContentIsDiscardedWithinABoundBeforeTheNextRequest() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/old", redirect(302, "/new", contentBytes = 100))
            rig.on("http://a.test/new", ok())
            follower(rig).reply(get("http://a.test/old")).close()
            val first = rig.replies.first()
            assertEquals(16_384L, first.discarded?.inWholeBytes)
            assertEquals(1, first.releases)
            rig.assertAllClosedOnce()
        }

    @Test
    fun aFailureOfALaterHopClosesWhatWasHeld() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, "http://b.test/b"))
            rig.on("http://b.test/b", redirect(302, "http://c.test/c"))
            rig.on("http://c.test/c", ok())
            rig.refuseDial(Origin("http://c.test"))
            val failure = follower(rig).failure(get("http://a.test/a"))
            assertIs<NotProcessed>(failure)
            assertEquals(2, rig.replies.size)
            rig.assertAllClosedOnce()
        }

    @Test
    fun cancellingInTheMiddleOfAChainClosesEveryReplyOnce() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, "/b"))
            rig.on("http://a.test/b", redirect(302, "/c"))
            rig.on("http://a.test/c", Script.Hang)
            val job = launch { follower(rig).send(get("http://a.test/a")) }
            runCurrent()
            assertEquals(3, rig.sent.size)
            job.cancel()
            runCurrent()
            assertTrue(job.isCancelled)
            assertEquals(2, rig.replies.size)
            rig.assertAllClosedOnce()
        }

    @Test
    fun aTimeoutAroundTheCallCoversTheWholeChain() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, "/b"))
            rig.on("http://a.test/b", Script.Hang)
            var timedOut = false
            val job =
                async {
                    try {
                        withTimeout(5.seconds) { follower(rig).send(get("http://a.test/a")) }
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        timedOut = true
                    }
                }
            advanceTimeBy(4.seconds)
            runCurrent()
            assertTrue(!timedOut)
            advanceTimeBy(2.seconds)
            runCurrent()
            job.await()
            assertTrue(timedOut)
            rig.assertAllClosedOnce()
        }

    @Test
    fun theReplyHandedUpIsTheCallersToCloseAndClosingTwiceIsHarmless() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", redirect(302, "/b"))
            rig.on("http://a.test/b", ok())
            val reply = follower(rig).reply(get("http://a.test/a"))
            assertEquals(0, rig.replies.last().releases)
            reply.close()
            reply.close()
            rig.assertAllClosedOnce()
        }

    // ── across versions and origins ───────────────────────────────────────────────────────────────────────────

    @Test
    fun aChainGoesAcrossVersionsAndOriginsWithTheRulesOfEach() =
        runTest {
            val rig = Rig()
            val h1 = Origin("http://one.test")
            val h2 = Origin("https://two.test")
            val h3 = Origin("https://three.test")
            rig.versions[h1] = HttpVersion.Http11
            rig.versions[h2] = HttpVersion.Http2
            rig.versions[h3] = HttpVersion.Http3
            rig.on("http://one.test/a", redirect(301, "https://two.test/b", HttpVersion.Http11))
            rig.on("https://two.test/b", redirect(303, "https://three.test/c", HttpVersion.Http2))
            rig.on("https://three.test/c", redirect(307, "/d", HttpVersion.Http3))
            rig.on("https://three.test/d", ok(HttpVersion.Http3))
            val reply =
                follower(rig).reply(
                    post("http://one.test/a", repeatable(), "Authorization" to "x", "Content-Type" to "a/b", "Accept" to "*/*"),
                )
            assertEquals(HttpVersion.Http3, reply.head.version)
            assertEquals(listOf(h1, h2, h3, h3), rig.dialed)
            assertEquals(
                listOf(HttpVersion.Http11, HttpVersion.Http2, HttpVersion.Http3, HttpVersion.Http3),
                rig.sent.map { it.hopVersion },
            )
            assertEquals(listOf(Method.Post, Method.Get, Method.Get, Method.Get), rig.sent.map { it.method })
            assertEquals(
                listOf("accept"),
                rig.sent
                    .last()
                    .fieldsSeen
                    .map { it.first.lowercase() },
            )
            assertEquals(
                listOf(301, 303, 307),
                (reply.chain as RedirectChain.Followed).hops.map { it.status.code },
            )
            reply.close()
            rig.assertAllClosedOnce()
        }

    @Test
    fun anExpectOnAFollowedGetIsGoneButStaysWhenTheContentGoesAgain() =
        runTest {
            val gone = Rig()
            gone.on("http://a.test/a", redirect(303, "/b"))
            gone.on("http://a.test/b", ok())
            follower(gone).reply(post("http://a.test/a", repeatable(), "Expect" to "100-continue")).close()
            assertTrue(gone.sent[1].fieldsSeen.none { it.first.equals("expect", true) })

            val kept = Rig()
            kept.on("http://a.test/a", redirect(307, "/b"))
            kept.on("http://a.test/b", ok())
            follower(kept).reply(post("http://a.test/a", repeatable(), "Expect" to "100-continue")).close()
            assertEquals(
                "100-continue",
                kept.sent[1]
                    .fieldsSeen
                    .single { it.first.equals("expect", true) }
                    .second,
            )
        }

    // ── Retry-After on a followed 3xx (RFC 9110 section 10.2.3) ───────────────────────────────────────────────

    private fun later(
        status: Int,
        location: String,
        after: String,
    ): Script.Answer = Script.Answer(status, HttpVersion.Http11, listOf("Location" to location, "Retry-After" to after), 0)

    @Test
    fun aRetryAfterWithinTheBoundIsWaitedOutOnTheClockBeforeTheNextRequest() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", later(302, "/b", "2"))
            rig.on("http://a.test/b", ok())
            var reply: RedirectReply? = null
            val job = launch { reply = follower(rig, clock = SchedulerClock(testScheduler)).reply(get("http://a.test/a")) }
            runCurrent()
            assertEquals(1, rig.sent.size)
            advanceTimeBy(1_900)
            runCurrent()
            assertEquals(1, rig.sent.size)
            advanceTimeBy(200)
            runCurrent()
            job.join()
            assertEquals(2, rig.sent.size)
            reply!!.close()
            rig.assertAllClosedOnce()
        }

    @Test
    fun aRetryAfterBeyondTheBoundHandsBackTheRedirect() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", later(302, "/b", "6"))
            rig.on("http://a.test/b", ok())
            val clock = RecordingClock()
            val reply = follower(rig, clock = clock).reply(get("http://a.test/a"))
            assertEquals(1, rig.sent.size)
            assertEquals(302, reply.head.status.code)
            val chain = assertIs<RedirectChain.Stopped>(reply.chain)
            assertSame(NotFollowed.RetryAfterTooLong, chain.why)
            assertTrue(clock.slept.isEmpty())
            reply.close()
            rig.assertAllClosedOnce()
        }

    @Test
    fun theBoundIsInclusiveAndTheDefaultIsFiveSeconds() =
        runTest {
            val at = Redirects.Default as Redirects.Follow
            assertEquals(5.seconds, at.retryAfterUpTo)
            val rig = Rig()
            rig.on("http://a.test/a", later(301, "/b", "5"))
            rig.on("http://a.test/b", ok())
            val clock = RecordingClock()
            follower(rig, clock = clock).reply(get("http://a.test/a")).close()
            assertEquals(listOf(5_000_000_000L), clock.slept)
        }

    @Test
    fun aBoundOfZeroNeverWaitsAndHandsBackWhenTheServerAsks() =
        runTest {
            val never = (Redirects.Default as Redirects.Follow).withRetryAfterUpTo(Duration.ZERO)
            val rig = Rig()
            rig.on("http://a.test/a", later(302, "/b", "1"))
            rig.on("http://a.test/b", ok())
            val clock = RecordingClock()
            val reply = follower(rig, never, clock).reply(get("http://a.test/a"))
            assertSame(NotFollowed.RetryAfterTooLong, assertIs<RedirectChain.Stopped>(reply.chain).why)
            assertEquals(1, rig.sent.size)
            reply.close()
            // A server that asks for no wait is followed at once.
            val rig2 = Rig()
            rig2.on("http://a.test/a", later(302, "/b", "0"))
            rig2.on("http://a.test/b", ok())
            follower(rig2, never, clock).reply(get("http://a.test/a")).close()
            assertEquals(2, rig2.sent.size)
            assertTrue(clock.slept.isEmpty())
        }

    @Test
    fun aRetryAfterThatIsADateOrNotANumberOrTwiceIsFollowedAtOnce() =
        runTest {
            for (after in listOf("Wed, 21 Oct 2026 07:28:00 GMT", "soon", "", "-3", "99999999999")) {
                val rig = Rig()
                rig.on("http://a.test/a", later(302, "/b", after))
                rig.on("http://a.test/b", ok())
                val clock = RecordingClock()
                follower(rig, clock = clock).reply(get("http://a.test/a")).close()
                assertEquals(2, rig.sent.size, after)
                assertTrue(clock.slept.isEmpty(), after)
            }
        }

    @Test
    fun cancellingWhileWaitingOutARetryAfterClosesTheRepliesOnce() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", later(302, "/b", "3"))
            rig.on("http://a.test/b", ok())
            val job = launch { follower(rig, clock = SchedulerClock(testScheduler)).send(get("http://a.test/a")) }
            runCurrent()
            advanceTimeBy(1_000)
            job.cancel()
            runCurrent()
            assertEquals(1, rig.sent.size)
            rig.assertAllClosedOnce()
        }

    @Test
    fun aTimeoutAroundTheCallCutsAWaitShort() =
        runTest {
            val rig = Rig()
            rig.on("http://a.test/a", later(302, "/b", "4"))
            rig.on("http://a.test/b", ok())
            var timedOut = false
            val job =
                launch {
                    try {
                        withTimeout(2.seconds) { follower(rig, clock = SchedulerClock(testScheduler)).send(get("http://a.test/a")) }
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        timedOut = true
                    }
                }
            advanceTimeBy(2_100)
            runCurrent()
            job.join()
            assertTrue(timedOut)
            assertEquals(1, rig.sent.size)
            rig.assertAllClosedOnce()
        }
}

/** A clock on a test's virtual time: a sleep suspends until the scheduler has advanced that far. */
private class SchedulerClock(
    private val scheduler: TestCoroutineScheduler,
) : Clock {
    override fun now(): Nanos = Nanos(scheduler.currentTime * 1_000_000)

    override suspend fun sleepUntil(time: Nanos) {
        val left = time.raw - now().raw
        if (left > 0) delay((left + 999_999) / 1_000_000)
    }
}
