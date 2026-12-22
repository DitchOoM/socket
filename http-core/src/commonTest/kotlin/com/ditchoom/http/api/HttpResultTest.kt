package com.ditchoom.http.api

import com.ditchoom.http.Method
import com.ditchoom.http.Refused
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.NotEncoded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class HttpResultTest {
    private fun group(result: HttpResult<*>): String =
        when (result) {
            is HttpResult.Success -> "Success"
            is HttpResult.Redirect -> "Redirect"
            is HttpResult.ClientError -> "ClientError"
            is HttpResult.ServerError -> "ServerError"
            is HttpResult.Unreadable -> "Unreadable"
            is HttpResult.NotSent -> "NotSent"
            is HttpResult.NoResponse -> "NoResponse"
        }

    private fun of(code: Int): HttpResult<String> = HttpResult.of(Status(code)) { "v" }

    @Test
    fun everyStatusMapsToExactlyOneCase() {
        for (code in 100..599) {
            val result = of(code)
            val expected =
                when (code) {
                    in 100..199 -> "NoResponse"
                    in 200..299 -> "Success"
                    in 300..399 -> "Redirect"
                    in 400..499 -> "ClientError"
                    else -> "ServerError"
                }
            assertEquals(expected, group(result), "status $code")
            // The groups exclude each other: exactly one test of the group holds.
            val holds =
                listOf(
                    result is HttpResult.Success,
                    result is HttpResult.Redirect,
                    result is HttpResult.ClientError,
                    result is HttpResult.ServerError,
                    result is HttpResult.NoResponse,
                ).count { it }
            assertEquals(1, holds, "status $code")
            if (result is HttpAnswered) assertEquals(code, result.status.code, "status $code")
        }
    }

    @Test
    fun aSuccessHoldsItsValueAndItsExactStatus() {
        val created = of(201)
        assertIs<HttpResult.Success<String>>(created)
        assertEquals("v", created.value)
        assertEquals(Status.Created, created.status)
    }

    @Test
    fun theValueIsMadeOnlyForASuccess() {
        var made = 0
        for (code in 100..599) HttpResult.of(Status(code)) { made++ }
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
    fun unknownCodesAreOtherAndRegisteredOnesAreNot() {
        for (code in 400..599) {
            val result = of(code)
            val registered = Status(code).reasonPhrase.isNotEmpty()
            val other = result is HttpResult.ClientError.Other || result is HttpResult.ServerError.Other
            assertEquals(!registered, other, "status $code")
        }
        val unknown = of(499)
        assertIs<HttpResult.ClientError.Other>(unknown)
        assertEquals(Status(499), unknown.status)
        assertIs<HttpResult.ServerError.Other>(of(599))
        assertIs<HttpResult.ClientError.NotFound>(of(404))
        assertIs<HttpResult.ServerError.BadGateway>(of(502))
        assertIs<HttpResult.Redirect>(of(399))
    }

    @Test
    fun casesCarryWhatBelongsToThem() {
        val wait = RetryHint.After(30.seconds)
        val limited = HttpResult.of(Status.TooManyRequests, retryAfter = wait) { "v" }
        assertIs<HttpResult.ClientError.TooManyRequests>(limited)
        assertEquals(wait, limited.retryAfter)
        val busy = HttpResult.of(Status.ServiceUnavailable, retryAfter = wait) { "v" }
        assertIs<HttpResult.ServerError.ServiceUnavailable>(busy)
        assertEquals(wait, busy.retryAfter)
        val allowed = listOf(Method.Get, Method.Head)
        val wrong = HttpResult.of(Status.MethodNotAllowed, allowed = allowed) { "v" }
        assertIs<HttpResult.ClientError.MethodNotAllowed>(wrong)
        assertEquals(allowed, wrong.allowed)
        assertEquals(RetryHint.Unstated, (of(429) as HttpResult.ClientError.TooManyRequests).retryAfter)
    }

    @Test
    fun theNamedCodesAreTheStatusConstants() {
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
        // Both directions: a status registered in Status without a constant here (or the reverse) changes this count.
        val registered = (400..599).count { Status(it).reasonPhrase.isNotEmpty() }
        assertEquals(registered, named.size)
        assertEquals(named.size, named.map { it.second }.toSet().size)
    }

    @Test
    fun everyRegisteredErrorStatusHasItsOwnCaseWithThatStatus() {
        for (code in 400..599) {
            if (Status(code).reasonPhrase.isEmpty()) continue
            val result = of(code)
            assertIs<HttpAnswered>(result)
            assertEquals(code, result.status.code)
            assertFalse(result is HttpResult.ClientError.Other || result is HttpResult.ServerError.Other, "status $code")
        }
    }

    @Test
    fun unreadableKeepsACappedManagedCopyAndSaysTheFullSize() {
        val content = ByteArray(100_000) { (it % 251).toByte() }
        val big = HttpResult.Unreadable.of(Status.Ok, IllegalStateException("x"), content.size.toLong(), content.size) { content[it] }
        assertEquals(65_536, big.bytes.size)
        assertEquals(100_000L, big.bytes.originalSize)
        assertTrue(big.bytes.truncated)
        assertEquals(content[1_000], big.bytes[1_000])
        val small = HttpResult.Unreadable.of(Status.Ok, IllegalStateException("x"), 100_000L, content.size, capBytes = 10) { content[it] }
        assertEquals(10, small.bytes.size)
        assertEquals(100_000L, small.bytes.originalSize)
        val none = HttpResult.Unreadable.of(Status.Ok, IllegalStateException("x"), 5L, 5, capBytes = -1) { 1 }
        assertEquals(0, none.bytes.size)
        assertEquals(5L, none.bytes.originalSize)
        val whole = HttpResult.Unreadable.of(Status.Ok, IllegalStateException("x"), 3L, 3) { (it + 1).toByte() }
        assertEquals(3, whole.bytes.size)
        assertFalse(whole.bytes.truncated)
    }

    @Test
    fun theCopyIsOwnedItDoesNotChangeWhenTheSourceDoes() {
        val content = byteArrayOf(1, 2, 3)
        val unreadable = HttpResult.Unreadable.of(Status.Ok, IllegalStateException("x"), 3L, 3) { content[it] }
        content.fill(9)
        assertEquals(1.toByte(), unreadable.bytes[0])
        assertEquals(3, unreadable.bytes.copy().size)
    }

    @Test
    fun toStringNeverPrintsContent() {
        val secret = "hunter2-secret-token"
        val content = secret.encodeToByteArray()
        val unreadable =
            HttpResult.Unreadable.of(
                Status.Ok,
                IllegalArgumentException("bad value $secret"),
                content.size.toLong(),
                content.size,
            ) { content[it] }
        val text = unreadable.toString()
        assertFalse(text.contains("hunter2"), text)
        assertTrue(text.contains("200"), text)
        assertTrue(text.contains("IllegalArgumentException"), text)
        assertFalse(unreadable.bytes.toString().contains("hunter2"))
    }

    @Test
    fun equalCasesAreEqual() {
        assertEquals(of(404), of(404))
        assertEquals(of(404).hashCode(), of(404).hashCode())
        assertNotEquals<HttpResult<String>>(of(404), of(410))
        assertEquals(of(499), of(499))
        assertNotEquals<HttpResult<String>>(of(499), of(498))
        assertEquals(of(200), of(200))
        assertNotEquals<HttpResult<String>>(of(200), of(201))
        assertEquals(of(200).hashCode(), of(200).hashCode())
        assertEquals(of(302), of(302))
        val wait = RetryHint.After(5.seconds)
        assertEquals(
            HttpResult.of(Status.TooManyRequests, retryAfter = wait) { 1 },
            HttpResult.of(Status.TooManyRequests, retryAfter = wait) { 2 },
        )
        assertNotEquals(
            HttpResult.of(Status.TooManyRequests, retryAfter = wait) { 1 },
            HttpResult.of(Status.TooManyRequests, retryAfter = RetryHint.After(6.seconds)) { 1 },
        )
        val why = NotEncoded(IllegalStateException())
        assertEquals(HttpResult.NotSent(why), HttpResult.NotSent(why))
        assertNotEquals<HttpResult<Nothing>>(HttpResult.NotSent(why), HttpResult.NoResponse(why))
        assertEquals(HttpResultOr.Refused(Status.NotFound, "gone"), HttpResultOr.Refused(Status.NotFound, "gone"))
        assertNotEquals(HttpResultOr.Refused(Status.NotFound, "gone"), HttpResultOr.Refused(Status.NotFound, "here"))
        assertEquals(ChannelResult.Closed(1), ChannelResult.Closed(1))
        assertNotEquals<ChannelResult<Int, Nothing>>(ChannelResult.Closed(1), ChannelResult.Closed(2))
        assertEquals(ChannelResult.Rejected("no"), ChannelResult.Rejected("no"))
        assertEquals(ChannelResult.NotOpened(why), ChannelResult.NotOpened(why))
        val cause = IllegalStateException()
        assertEquals(
            HttpResult.Unreadable(Status.Ok, cause, Evidence.None),
            HttpResult.Unreadable(Status.Ok, cause, Evidence.None),
        )
    }

    @Test
    fun aDeclaredErrorIsOneMoreCaseOfTheSameWhen() {
        val results: List<HttpResultOr<String, String>> = listOf(of(200), HttpResultOr.Refused(Status.NotFound, "no room"), of(503))
        val names =
            results.map { got ->
                when (got) {
                    is HttpResult.Success -> "success ${got.value}"
                    is HttpResultOr.Refused -> "refused ${got.error}"
                    is HttpResult.Redirect -> "redirect"
                    is HttpResult.ClientError -> "client"
                    is HttpResult.ServerError -> "server"
                    is HttpResult.Unreadable -> "unreadable"
                    is HttpResult.NotSent -> "not sent"
                    is HttpResult.NoResponse -> "no response"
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
}
