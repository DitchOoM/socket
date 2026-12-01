package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.core.edge.OptionVerdict
import com.ditchoom.socket.quic.core.edge.StandbySource
import com.ditchoom.socket.quic.core.edge.standbySourceOfThisRuntime
import com.ditchoom.socket.quic.core.edge.verdictOn
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.ready.netStackOfThisRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The standby link on a device: the core holds Android's cellular standby only on a stack that can pin a socket to it.
 * qnet opens and connects a socket in one call, so on the native stack no standby link is held and a connect asking for
 * one is refused typed, before any socket opens.
 */
class AndroidStandbyLinkTests {
    @Test
    fun theStandbyLinkIsHeldOnlyWhereASocketCanBePinned() {
        val options = QuicOptions(alpnProtocols = listOf("test"), standbyLink = StandbyLink.KeepCellularReady)
        when (netStackOfThisRuntime) {
            is NetStack.Native -> {
                assertIs<StandbySource.None>(standbySourceOfThisRuntime)
                val refused = assertIs<OptionVerdict.Refused>(verdictOn(options))
                assertEquals<QuicRefusal>(QuicRefusal.StandbyLinkNotHeld, refused.refusal)
            }
            is NetStack.Jdk -> {
                assertIs<StandbySource.Holdable>(standbySourceOfThisRuntime)
                assertIs<OptionVerdict.Honoured>(verdictOn(options))
            }
        }
    }
}
