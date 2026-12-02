package com.ditchoom.socket.quic

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.transport.NetworkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A refusal or a radio that never appeared is not retried at the peer's other addresses. */
class PinnedRadioTests {
    @Test
    fun onlyAPathTheRadioLacksToOneAddressIsWorthAnotherCandidate() {
        val radio = NetworkKind.Wifi
        assertEquals(AttemptVerdict.Fatal, quicConnectVerdict(notPinnable(radio, PinnedRadioRefusal.EngineCannotPin)))
        assertEquals(
            AttemptVerdict.TryOthers,
            quicConnectVerdict(PinnedRadioUnavailableException(radio, PinnedRadioUnavailable.NoPath(RuntimeException("unsatisfied")))),
        )
        for (sameEverywhere in listOf(
            PinnedRadioUnavailable.NotAttached(5.seconds),
            PinnedRadioUnavailable.NotPermitted(RuntimeException("no CHANGE_NETWORK_STATE")),
            PinnedRadioUnavailable.NoPlatformContext,
        )) {
            assertEquals(
                AttemptVerdict.Fatal,
                quicConnectVerdict(PinnedRadioUnavailableException(radio, sameEverywhere)),
                "$sameEverywhere",
            )
        }
    }
}
