package com.ditchoom.websocket

import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.PeerReason
import kotlin.test.Test
import kotlin.test.assertIs

/** The decided table of kinds (error-kinds followers, section websocket): what each failure and close code tells an app to do. */
class WsFailureKindTest {
    @Test
    fun theDialIsNoConnection() {
        assertIs<FailureKind.NoConnection>(WsDialFailure.Refused.kind)
        assertIs<FailureKind.NoConnection>(WsDialFailure.Unanswered.kind)
    }

    @Test
    fun aRefusedUpgradeReadsItsStatusAsHttpDoes() {
        assertIs<FailureKind.Declined.LoginNeeded>(WsRefusal.Status(Status.Unauthorized, PeerReason.None, RetryHint.Unstated).kind)
        assertIs<FailureKind.Declined>(WsRefusal.Status(Status.Forbidden, PeerReason.None, RetryHint.Unstated).kind)
        assertIs<FailureKind.Busy>(WsRefusal.Status(Status(503), PeerReason.None, RetryHint.Unstated).kind)
        assertIs<FailureKind.PeerBroken>(WsRefusal.Invalid(HandshakeFault.Upgrade).kind)
    }

    @Test
    fun textThatIsNotUtf8IsAWrongCall() {
        assertIs<FailureKind.WrongCall>(WsTextRefused.Malformed(3).kind)
    }

    @Test
    fun closeCodesSayWhatToDo() {
        fun kind(raw: Int) = End.PeerClosed(WsCloseCode.of(raw), PeerReason.None).kind
        for (raw in listOf(1000, 1001)) assertIs<FailureKind.NoConnection>(kind(raw), "$raw")
        assertIs<FailureKind.Declined>(kind(1008))
        assertIs<FailureKind.Declined>(kind(3003))
        for (raw in listOf(1012, 1013)) assertIs<FailureKind.Busy>(kind(raw), "$raw")
        for (raw in listOf(1002, 1003, 1007, 1011)) assertIs<FailureKind.PeerBroken>(kind(raw), "$raw")
        assertIs<FailureKind.WrongCall>(kind(1009))
        assertIs<FailureKind.Declined.LoginNeeded>(kind(3000))
        assertIs<FailureKind.NoConnection>(kind(4000))
    }
}
