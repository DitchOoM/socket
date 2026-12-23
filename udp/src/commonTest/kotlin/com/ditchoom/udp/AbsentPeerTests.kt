package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a connected channel does with the word that its peer cannot be reached. */
class AbsentPeerTests {
    private val peer = AbsentPeer()

    @Test
    fun oneSendTellsWhatAReadHeard() {
        assertEquals(AbsentPeer.Word.None, peer.take())
        peer.heard()
        peer.heard()
        assertEquals(AbsentPeer.Word.CannotBeReached, peer.take())
        assertEquals(AbsentPeer.Word.None, peer.take())
    }

    /** The word is about the path as it was. A datagram that came after it says that the peer is there, so no send is dropped for it. */
    @Test
    fun aDatagramOfThePeerTakesTheWordBack() {
        peer.heard()
        peer.landed()
        assertEquals(AbsentPeer.Word.None, peer.take())
        peer.heard()
        assertEquals(AbsentPeer.Word.CannotBeReached, peer.take())
    }
}
