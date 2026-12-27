package com.ditchoom.quic.quiche

import com.ditchoom.quic.NoTrustAnchorsException
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A host without root certificates refuses the connect with where it looked; nothing is thrown at the app. */
class NoSystemRootsTests {
    @Test
    fun aHostWithoutRootsRefusesTheConnectAsAValue() =
        recordedBlocking {
            val refused = assertIs<QuicConnect.Refused>(answered { throw NoTrustAnchorsException(listOf("/etc/ssl/certs")) })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoSystemRoots(listOf("/etc/ssl/certs")), refused.refusal)
        }
}
