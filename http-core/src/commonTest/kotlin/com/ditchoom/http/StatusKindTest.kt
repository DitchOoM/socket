package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.Unsuccessful
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Wait
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** What every status that is no success means to the app. A line that changes here changes what apps show. */
class StatusKindTest {
    private fun kindOf(
        code: Int,
        vararg fields: Pair<FieldName, String>,
    ): FailureKind {
        val list = FieldList(BufferFactory.managed())
        for ((name, value) in fields) list.add(name, value)
        val head = ResponseHead(Status(code), HttpVersion.Http11, list)
        val kind = assertIs<Unsuccessful>(HttpResult.of(head, Evidence.None) { "no success" }, "$code").kind
        assertEquals(kind, head.status.failureKind(head.retryAfter()), "$code asked of the status")
        return kind
    }

    @Test
    fun everyStatusHasItsKind() {
        val named =
            mapOf(
                401 to FailureKind.loginNeeded,
                407 to FailureKind.needsUser(UserAction.SignInToNetwork),
                408 to FailureKind.tooSlow,
                423 to FailureKind.busy,
                425 to FailureKind.busy,
                429 to FailureKind.busy,
                501 to FailureKind.declined,
                502 to FailureKind.noConnection,
                503 to FailureKind.busy,
                504 to FailureKind.tooSlow,
                505 to FailureKind.declined,
                507 to FailureKind.needsUser(UserAction.FreeSpace),
                510 to FailureKind.declined,
                511 to FailureKind.needsUser(UserAction.SignInToNetwork),
            )
        for (code in 300..599) {
            val rest = if (code < 500) FailureKind.declined else FailureKind.peerBroken
            assertEquals(named[code] ?: rest, kindOf(code), "$code")
        }
    }

    /** The wait is the server's word: without one there is none, and no number of ours. */
    @Test
    fun onlyTheServerSaysHowLongItIsBusy() {
        for (code in listOf(423, 425, 429, 503)) {
            assertEquals<FailureKind>(FailureKind.busy(Wait.Unstated), kindOf(code), "$code")
            assertEquals<FailureKind>(FailureKind.busy(Wait.AtLeast(30.seconds)), kindOf(code, FieldNames.RetryAfter to "30"), "$code")
        }
        assertEquals<FailureKind>(FailureKind.declined, kindOf(413), "larger than it takes")
        assertEquals<FailureKind>(FailureKind.busy(Wait.AtLeast(30.seconds)), kindOf(413, FieldNames.RetryAfter to "30"), "for now")
        assertEquals<FailureKind>(FailureKind.declined, kindOf(404, FieldNames.RetryAfter to "30"), "no wait makes it be there")
    }

    /** Our own head over a limit is the call's; what the peer sent over ours is the peer's. */
    @Test
    fun aLimitSaysWhoWentOverIt() {
        assertEquals<FailureKind>(FailureKind.wrongCall, End.Overrun(HttpLimit.SentHeadBytes, 9).kind)
        assertEquals<FailureKind>(FailureKind.peerBroken, End.Overrun(HttpLimit.HeadBytes, 9).kind)
    }
}
