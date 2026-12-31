@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.io

import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.SourceAddressRejection
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import kotlin.test.Test
import kotlin.test.assertEquals

/** An open that opened nothing and a datagram that was not taken say what to do about it, in the words of every other call, and where they come from. */
class AnswersAreFailuresTests {
    private fun assertSaid(rows: List<Triple<Failure, FailureKind, String>>) {
        for ((failure, kind, text) in rows) {
            assertEquals(kind, failure.kind, "$failure")
            assertEquals(text, failure.toString())
        }
    }

    @Test
    fun aStreamThatWasNotOpened() {
        val full = Busy(BusyKind.Queue)
        assertSaid(
            listOf(
                Triple(
                    StreamNotOpened.ConnectionEnded(End.PeerFinished),
                    End.PeerFinished.kind,
                    "Failure/Io/StreamNotOpened/ConnectionEnded(${End.PeerFinished})",
                ),
                Triple(StreamNotOpened.DeadlinePassed, FailureKind.busy, "Failure/Io/StreamNotOpened/DeadlinePassed"),
                Triple(StreamNotOpened.Intercepted(full), full.kind, "Failure/Io/StreamNotOpened/Intercepted($full)"),
            ),
        )
    }

    @Test
    fun aDatagramThatWasNotTaken() {
        assertSaid(
            listOf(
                Triple(DatagramSend.Dropped.Full, FailureKind.busy, "Failure/Io/DatagramSend/Dropped(Full)"),
                Triple(DatagramSend.Dropped.TooBig, FailureKind.wrongCall, "Failure/Io/DatagramSend/Dropped(TooBig)"),
                Triple(DatagramSend.Dropped.Unreachable, FailureKind.noConnection, "Failure/Io/DatagramSend/Dropped(Unreachable)"),
                Triple(DatagramSend.Dropped.Closed, FailureKind.stopped, "Failure/Io/DatagramSend/Dropped(Closed)"),
                Triple(
                    DatagramSend.Failed(DatagramSendError.NotPermitted(1)),
                    FailureKind.needsUser(UserAction.ChangeSystemPolicy),
                    "Failure/Io/DatagramSend/Failed(send not permitted (errno=1))",
                ),
                Triple(
                    DatagramSend.Failed(DatagramSendError.BroadcastRefused),
                    FailureKind.wrongCall,
                    "Failure/Io/DatagramSend/Failed(broadcast destination, and the socket did not ask for broadcast)",
                ),
                Triple(
                    DatagramSend.Failed(DatagramSendError.SourceAddressUnavailable("192.0.2.1", SourceAddressRejection.WrongFamily)),
                    FailureKind.wrongCall,
                    "Failure/Io/DatagramSend/Failed(cannot send from '192.0.2.1': it is not this socket's address family)",
                ),
                Triple(
                    DatagramSend.Failed(DatagramSendError.OsError(5)),
                    FailureKind.unexpected,
                    "Failure/Io/DatagramSend/Failed(send failed (errno=5))",
                ),
            ),
        )
    }
}
