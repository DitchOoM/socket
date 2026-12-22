package com.ditchoom.http.api

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.OriginalSize
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class HttpResultTest {
    private fun head(
        code: Int,
        vararg fields: Pair<FieldName, String>,
    ): ResponseHead {
        if (fields.isEmpty()) return ResponseHead(Status(code), HttpVersion.Http11, Fields.Empty)
        val list = FieldList(BufferFactory.managed())
        for ((name, value) in fields) list.add(name, value)
        return ResponseHead(Status(code), HttpVersion.Http11, list)
    }

    private fun of(
        code: Int,
        vararg fields: Pair<FieldName, String>,
    ): HttpResult<String> = HttpResult.of(head(code, *fields), Evidence.None) { "v" }

    private fun group(result: HttpResult<*>): String =
        when (result) {
            is HttpResult.Success -> "Success"
            is HttpResult.Redirection -> "Redirection"
            is HttpResult.ClientError -> "ClientError"
            is HttpResult.ServerError -> "ServerError"
            is HttpResult.Unreadable -> "Unreadable"
            is HttpResult.NotSent -> "NotSent"
            is HttpResult.NoResponse -> "NoResponse"
            is HttpResult.Incomplete -> "Incomplete"
        }

    @Test
    fun everyStatusMapsToExactlyOneCase() {
        for (code in 100..599) {
            val result = of(code)
            val expected =
                when (code) {
                    in 100..199 -> "NoResponse"
                    in 200..299 -> "Success"
                    in 300..399 -> "Redirection"
                    in 400..499 -> "ClientError"
                    else -> "ServerError"
                }
            assertEquals(expected, group(result), "status $code")
            if (result is HttpAnswered) assertEquals(code, result.status.code, "status $code")
            if (result is HttpFailed) assertEquals(code, result.head.status.code, "status $code")
        }
    }

    @Test
    fun aSuccessHoldsItsValueAndItsExactStatusAndNothingElse() {
        val created = of(201)
        assertIs<HttpResult.Success<String>>(created)
        assertEquals("v", created.value)
        assertEquals(Status.Created, created.status)
        assertFalse(created is HttpFailed)
    }

    @Test
    fun theValueIsMadeOnlyForASuccess() {
        var made = 0
        for (code in 100..599) HttpResult.of(head(code), Evidence.None) { made++ }
        assertEquals(100, made)
    }

    @Test
    fun aFinalInformationalStatusIsNoResponseRefusedByItsStatus() {
        val result = of(101)
        assertIs<HttpResult.NoResponse>(result)
        val why = result.why
        assertIs<Refused>(why)
        assertEquals(Status.SwitchingProtocols, why.status)
    }

    @Test
    fun redirectionsAreToldApart() {
        assertIs<HttpResult.Redirection.NotModified>(of(304))
        val moved = of(301, FieldNames.Location to "/elsewhere")
        assertIs<HttpResult.Redirection.NotFollowed>(moved)
        assertEquals("/elsewhere", moved.location)
        assertSame(com.ditchoom.http.NotFollowed.TurnedOff, moved.why)
        assertSame(com.ditchoom.http.RedirectChain.None, moved.chain)
        assertIs<HttpResult.Redirection.Other>(of(301))
        assertIs<HttpResult.Redirection.Other>(of(300, FieldNames.Location to "/x"))
        assertIs<HttpResult.Redirection.NotFollowed>(of(307, FieldNames.Location to "/x"))
    }

    @Test
    fun unknownCodesAreOtherAndRegisteredOnesAreNot() {
        for (code in 400..599) {
            val registered = Status(code).reasonPhrase.isNotEmpty()
            val result = of(code)
            val other = result is HttpResult.ClientError.Other || result is HttpResult.ServerError.Other
            assertEquals(!registered, other, "status $code")
        }
        val unknown = of(499)
        assertIs<HttpResult.ClientError.Other>(unknown)
        assertEquals(Status(499), unknown.status)
        assertIs<HttpResult.ServerError.Other>(of(599))
        assertIs<HttpResult.ClientError.NotFound>(of(404))
        assertIs<HttpResult.ServerError.BadGateway>(of(502))
    }

    @Test
    fun failuresKeepTheHeadAndTheContentTheyWereGiven() {
        val h = head(404, FieldName("etag") to "abc")
        val content = Evidence.None
        val result = HttpResult.of(h, content) { "v" }
        assertIs<HttpResult.ClientError.NotFound>(result)
        assertSame(h, result.head)
        assertSame(content, result.content)
    }

    @Test
    fun conveniencesReadTheHead() {
        val limited = of(429, FieldNames.RetryAfter to "30")
        assertIs<HttpResult.ClientError.TooManyRequests>(limited)
        assertEquals(RetryHint.After(30.seconds).delay, (limited.retryAfter as RetryHint.After).delay)
        assertEquals(RetryHint.Unstated, (of(503) as HttpResult.ServerError.ServiceUnavailable).retryAfter)
        assertTrue((of(413, FieldNames.RetryAfter to "5") as HttpFailed).retryAfter is RetryHint.After)
        assertTrue((of(301, FieldNames.RetryAfter to "5", FieldNames.Location to "/x") as HttpFailed).retryAfter is RetryHint.After)
        val wrong = of(405, FieldNames.Allow to "GET, HEAD", FieldNames.Allow to "POST")
        assertIs<HttpResult.ClientError.MethodNotAllowed>(wrong)
        assertEquals(listOf(Method.Get, Method.Head, Method.Post), wrong.allowed)
        assertEquals(emptyList(), (of(405) as HttpResult.ClientError.MethodNotAllowed).allowed)
        val denied = of(401, FieldNames.WwwAuthenticate to "Basic realm=\"a\"", FieldNames.WwwAuthenticate to "Bearer")
        assertIs<HttpResult.ClientError.Unauthorized>(denied)
        assertEquals(listOf("Basic realm=\"a\"", "Bearer"), denied.challenges)
    }

    @Test
    fun theNamedCodesAreTheStatusConstantsAndTheObjectIsTheSameList() {
        val named =
            listOf(
                Triple("BadRequest", BadRequest, Status.BadRequest.code),
                Triple("Unauthorized", Unauthorized, Status.Unauthorized.code),
                Triple("PaymentRequired", PaymentRequired, Status.PaymentRequired.code),
                Triple("Forbidden", Forbidden, Status.Forbidden.code),
                Triple("NotFound", NotFound, Status.NotFound.code),
                Triple("MethodNotAllowed", MethodNotAllowed, Status.MethodNotAllowed.code),
                Triple("NotAcceptable", NotAcceptable, Status.NotAcceptable.code),
                Triple("ProxyAuthenticationRequired", ProxyAuthenticationRequired, Status.ProxyAuthenticationRequired.code),
                Triple("RequestTimeout", RequestTimeout, Status.RequestTimeout.code),
                Triple("Conflict", Conflict, Status.Conflict.code),
                Triple("Gone", Gone, Status.Gone.code),
                Triple("LengthRequired", LengthRequired, Status.LengthRequired.code),
                Triple("PreconditionFailed", PreconditionFailed, Status.PreconditionFailed.code),
                Triple("ContentTooLarge", ContentTooLarge, Status.ContentTooLarge.code),
                Triple("UriTooLong", UriTooLong, Status.UriTooLong.code),
                Triple("UnsupportedMediaType", UnsupportedMediaType, Status.UnsupportedMediaType.code),
                Triple("RangeNotSatisfiable", RangeNotSatisfiable, Status.RangeNotSatisfiable.code),
                Triple("ExpectationFailed", ExpectationFailed, Status.ExpectationFailed.code),
                Triple("MisdirectedRequest", MisdirectedRequest, Status.MisdirectedRequest.code),
                Triple("UnprocessableContent", UnprocessableContent, Status.UnprocessableContent.code),
                Triple("TooEarly", TooEarly, Status.TooEarly.code),
                Triple("UpgradeRequired", UpgradeRequired, Status.UpgradeRequired.code),
                Triple("PreconditionRequired", PreconditionRequired, Status.PreconditionRequired.code),
                Triple("TooManyRequests", TooManyRequests, Status.TooManyRequests.code),
                Triple("RequestHeaderFieldsTooLarge", RequestHeaderFieldsTooLarge, Status.RequestHeaderFieldsTooLarge.code),
                Triple("UnavailableForLegalReasons", UnavailableForLegalReasons, Status.UnavailableForLegalReasons.code),
                Triple("InternalServerError", InternalServerError, Status.InternalServerError.code),
                Triple("NotImplemented", NotImplemented, Status.NotImplemented.code),
                Triple("BadGateway", BadGateway, Status.BadGateway.code),
                Triple("ServiceUnavailable", ServiceUnavailable, Status.ServiceUnavailable.code),
                Triple("GatewayTimeout", GatewayTimeout, Status.GatewayTimeout.code),
                Triple("HttpVersionNotSupported", HttpVersionNotSupported, Status.HttpVersionNotSupported.code),
                Triple("NetworkAuthenticationRequired", NetworkAuthenticationRequired, Status.NetworkAuthenticationRequired.code),
            )
        for ((name, constant, status) in named) assertEquals(status, constant, name)
        for ((inObject, bare) in listOf(
            StatusCodes.BadRequest to BadRequest,
            StatusCodes.Unauthorized to Unauthorized,
            StatusCodes.PaymentRequired to PaymentRequired,
            StatusCodes.Forbidden to Forbidden,
            StatusCodes.NotFound to NotFound,
            StatusCodes.MethodNotAllowed to MethodNotAllowed,
            StatusCodes.NotAcceptable to NotAcceptable,
            StatusCodes.ProxyAuthenticationRequired to ProxyAuthenticationRequired,
            StatusCodes.RequestTimeout to RequestTimeout,
            StatusCodes.Conflict to Conflict,
            StatusCodes.Gone to Gone,
            StatusCodes.LengthRequired to LengthRequired,
            StatusCodes.PreconditionFailed to PreconditionFailed,
            StatusCodes.ContentTooLarge to ContentTooLarge,
            StatusCodes.UriTooLong to UriTooLong,
            StatusCodes.UnsupportedMediaType to UnsupportedMediaType,
            StatusCodes.RangeNotSatisfiable to RangeNotSatisfiable,
            StatusCodes.ExpectationFailed to ExpectationFailed,
            StatusCodes.MisdirectedRequest to MisdirectedRequest,
            StatusCodes.UnprocessableContent to UnprocessableContent,
            StatusCodes.TooEarly to TooEarly,
            StatusCodes.UpgradeRequired to UpgradeRequired,
            StatusCodes.PreconditionRequired to PreconditionRequired,
            StatusCodes.TooManyRequests to TooManyRequests,
            StatusCodes.RequestHeaderFieldsTooLarge to RequestHeaderFieldsTooLarge,
            StatusCodes.UnavailableForLegalReasons to UnavailableForLegalReasons,
            StatusCodes.InternalServerError to InternalServerError,
            StatusCodes.NotImplemented to NotImplemented,
            StatusCodes.BadGateway to BadGateway,
            StatusCodes.ServiceUnavailable to ServiceUnavailable,
            StatusCodes.GatewayTimeout to GatewayTimeout,
            StatusCodes.HttpVersionNotSupported to HttpVersionNotSupported,
            StatusCodes.NetworkAuthenticationRequired to NetworkAuthenticationRequired,
        )) {
            assertEquals(inObject, bare)
        }
        val registered = (400..599).count { Status(it).reasonPhrase.isNotEmpty() }
        assertEquals(registered, named.size)
        assertEquals(named.size, named.map { it.second }.toSet().size)
    }

    @Test
    fun unreadableKeepsACappedManagedCopyAndSaysTheFullSize() {
        val content = ByteArray(100_000) { (it % 251).toByte() }
        val h = head(200)
        val big = HttpResult.Unreadable.of(h, IllegalStateException("x"), content.size.toLong(), content.size) { content[it] }
        assertEquals(65_536, big.content.size)
        assertEquals(OriginalSize.Exactly(100_000L), big.content.originalSize)
        assertTrue(big.content.truncated)
        assertEquals(content[1_000], big.content[1_000])
        assertSame(h, big.head)
        val small = HttpResult.Unreadable.of(h, IllegalStateException("x"), 100_000L, content.size, capBytes = 10) { content[it] }
        assertEquals(10, small.content.size)
        val none = HttpResult.Unreadable.of(h, IllegalStateException("x"), 5L, 5, capBytes = -1) { 1 }
        assertEquals(0, none.content.size)
        assertEquals(OriginalSize.Exactly(5L), none.content.originalSize)
        val whole = HttpResult.Unreadable.of(h, IllegalStateException("x"), 3L, 3) { (it + 1).toByte() }
        assertFalse(whole.content.truncated)
    }

    @Test
    fun theCopyIsOwnedItDoesNotChangeWhenTheSourceDoes() {
        val content = byteArrayOf(1, 2, 3)
        val unreadable = HttpResult.Unreadable.of(head(200), IllegalStateException("x"), 3L, 3) { content[it] }
        content.fill(9)
        assertEquals(1.toByte(), unreadable.content[0])
        assertEquals(3, unreadable.content.copy().size)
    }

    @Test
    fun toStringNeverPrintsContent() {
        val secret = "hunter2-secret-token"
        val content = secret.encodeToByteArray()
        val unreadable =
            HttpResult.Unreadable.of(
                head(200),
                IllegalArgumentException("bad value $secret"),
                content.size.toLong(),
                content.size,
            ) { content[it] }
        val text = unreadable.toString()
        assertFalse(text.contains("hunter2"), text)
        assertTrue(text.contains("200"), text)
        assertTrue(text.contains("IllegalArgumentException"), text)
    }

    @Test
    fun equalCasesAreEqual() {
        val h = head(404)
        assertEquals(HttpResult.of(h, Evidence.None) { 1 }, HttpResult.of(h, Evidence.None) { 2 })
        assertEquals(HttpResult.of(h, Evidence.None) { 1 }.hashCode(), HttpResult.of(h, Evidence.None) { 2 }.hashCode())
        assertNotEquals<HttpResult<Int>>(HttpResult.of(h, Evidence.None) { 1 }, HttpResult.of(head(410), Evidence.None) { 1 })
        assertEquals(HttpResult.success(1), HttpResult.success(1))
        assertNotEquals(HttpResult.success(1), HttpResult.success(2))
        assertNotEquals(HttpResult.success(1), HttpResult.success(1, Status.Created))
        val why = NotEncoded(IllegalStateException())
        assertEquals(HttpResult.notSent(why), HttpResult.notSent(why))
        assertNotEquals(HttpResult.notSent(why), HttpResult.noResponse(why))
        assertEquals(HttpResultOr.Refused(h, "gone"), HttpResultOr.Refused(h, "gone"))
        assertNotEquals(HttpResultOr.Refused(h, "gone"), HttpResultOr.Refused(h, "here"))
        assertEquals(ChannelResult.Closed(1), ChannelResult.Closed(1))
        assertEquals(ChannelResult.Rejected(h, "no"), ChannelResult.Rejected(h, "no"))
        assertEquals(ChannelResult.NotOpened(why), ChannelResult.NotOpened(why))
        assertEquals(WithHead(h, 1), WithHead(h, 1))
        val cause = IllegalStateException()
        val undecodable = Undecodable(cause, Evidence.None)
        assertEquals(HttpResult.unreadable(h, undecodable), HttpResult.unreadable(h, undecodable))
    }

    /** The same bytes in a new object: what a test of an application builds to compare with what the client returned. */
    private fun evidenceOf(text: String): Evidence {
        val bytes = text.encodeToByteArray()
        return com.ditchoom.outcome
            .EvidenceBudget()
            .capture(bytes.size.toLong(), bytes.size) { bytes[it] }
    }

    @Test
    fun casesWithTheSameStatusFieldsAndBytesAreEqualWhateverObjectsHoldThem() {
        val a = HttpResult.answered(head(404, FieldNames.Location to "/x"), evidenceOf("gone"))
        val b = HttpResult.answered(head(404, FieldNames.Location to "/x"), evidenceOf("gone"))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(HttpResult.ClientError.NotFound::class, a::class)
        assertNotEquals<HttpResult<Nothing>>(a, HttpResult.answered(head(404, FieldNames.Location to "/y"), evidenceOf("gone")))
        assertNotEquals<HttpResult<Nothing>>(a, HttpResult.answered(head(404, FieldNames.Location to "/x"), evidenceOf("gonE")))
        assertNotEquals<HttpResult<Nothing>>(a, HttpResult.answered(head(404), evidenceOf("gone")))
        assertEquals(HttpResult.answered(head(404), Evidence.None), HttpResult.answered(head(404), Evidence.None))
        assertEquals(WithHead(head(200, FieldNames.Location to "/x"), 1), WithHead(head(200, FieldNames.Location to "/x"), 1))
        val cause = IllegalStateException()
        assertEquals(
            HttpResult.unreadable(head(200), Undecodable(cause, evidenceOf("bad"))),
            HttpResult.unreadable(head(200), Undecodable(cause, evidenceOf("bad"))),
        )
        assertEquals(HttpResultOr.Refused(head(409), "taken"), HttpResultOr.Refused(head(409), "taken"))
    }

    /** What a user writes in a test: a fake client built only from the public factories. */
    private class FakeRooms(
        private val answer: HttpResultOr<String, String>,
    ) {
        fun room(): HttpResultOr<String, String> = answer
    }

    @Test
    fun aFakeIsWrittenFromThePublicFactoriesAlone() {
        val ok = FakeRooms(HttpResult.success("lobby")).room()
        assertEquals("lobby", ok.orReturn { error("unexpected $it") })
        val gone = FakeRooms(HttpResultOr.Refused(head(404), "no room")).room()
        var seen = ""
        val value =
            run {
                gone.orReturn { why ->
                    seen =
                        when (why) {
                            is HttpResultOr.Refused<*> -> "refused ${why.error}"
                            is HttpResult.Redirection -> "redirection"
                            is HttpResult.ClientError -> "client"
                            is HttpResult.ServerError -> "server"
                            is HttpResult.Unreadable -> "unreadable"
                            is HttpResult.NotSent -> "not sent"
                            is HttpResult.NoResponse -> "no response"
                            is HttpResult.Incomplete -> "incomplete"
                        }
                    return@run "left"
                }
            }
        assertEquals("left", value)
        assertEquals("refused no room", seen)
        assertIs<HttpResult.ServerError.ServiceUnavailable>(HttpResult.answered(head(503)))
    }

    @Test
    fun aDeclaredErrorIsOneMoreCaseOfTheSameWhen() {
        val results: List<HttpResultOr<String, String>> = listOf(of(200), HttpResultOr.Refused(head(404), "no room"), of(503))
        val names =
            results.map { got ->
                when (got) {
                    is HttpResult.Success -> "success ${got.value}"
                    is HttpResultOr.Refused -> "refused ${got.error}"
                    is HttpResult.Redirection -> "redirection"
                    is HttpResult.ClientError -> "client"
                    is HttpResult.ServerError -> "server"
                    is HttpResult.Unreadable -> "unreadable"
                    is HttpResult.NotSent -> "not sent"
                    is HttpResult.NoResponse -> "no response"
                    is HttpResult.Incomplete -> "incomplete"
                }
            }
        assertEquals(listOf("success v", "refused no room", "server"), names)
        val channel: ChannelResult<Int, String> = ChannelResult.Closed(7)
        val text =
            when (channel) {
                is ChannelResult.Closed -> "closed ${channel.value}"
                is ChannelResult.Rejected -> "rejected ${channel.error}"
                is ChannelResult.NotOpened -> "not opened"
            }
        assertEquals("closed 7", text)
    }

    @Test
    fun aTwoXxWhoseContentWasCutIsIncompleteAndKeepsItsHeadAndHowFarItGot() {
        val cut = HttpResult.Incomplete(head(206), End.PeerReset(com.ditchoom.outcome.EndCode.None), 1024.bytes)
        assertEquals(206, cut.status.code)
        assertEquals(1024.bytes, cut.received)
        val seen =
            runCatching {
                val r: HttpResult<String> = cut
                r.orReturn { throw IllegalStateException(it::class.simpleName) }
            }.exceptionOrNull()
        assertEquals("Incomplete", seen?.message)
    }
}
