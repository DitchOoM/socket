package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class CloseCodeTests {
    private enum class ChatClose(
        override val code: Long,
    ) : CloseCode {
        UserLeft(1),
        TooManyMessages(2),
        Huge(1L shl 40),
    }

    private class Stack(
        override val wire: Long,
    ) : StackCode {
        override val name: String get() = "STACK"
    }

    private fun closedBy(wire: Long) = End.PeerClosed(RawCode(wire), PeerReason.None)

    @Test
    fun aKnownCodeIsAnswerdInTheAppsOwnType() {
        val said = closedBy(2).closedWith<ChatClose>()
        assertSame(ChatClose.TooManyMessages, assertIs<PeerSaid.Known<ChatClose>>(said).code)
    }

    @Test
    fun aMatchOverTheAnswerNeedsNoElse() {
        val described =
            when (val said = closedBy(1).closedWith<ChatClose>()) {
                is PeerSaid.Known -> "known ${said.code}"
                is PeerSaid.Unknown -> "unknown ${said.wire}"
                PeerSaid.NoClose -> "no close"
            }
        assertEquals("known UserLeft", described)
    }

    @Test
    fun aNumberTheAppDoesNotHaveIsTheNumber() {
        assertEquals(99L, assertIs<PeerSaid.Unknown>(closedBy(99).closedWith<ChatClose>()).wire)
    }

    @Test
    fun anEndThatIsNoCloseOfThePeersAppSaysSo() {
        assertSame(PeerSaid.NoClose, End.PeerFinished.closedWith<ChatClose>())
        assertSame(PeerSaid.NoClose, End.WeClosed(RawCode(1)).closedWith<ChatClose>())
        assertSame(PeerSaid.NoClose, End.PeerReset(RawCode(1)).closedWith<ChatClose>())
        assertSame(PeerSaid.NoClose, End.PeerClosed(EndCode.None, PeerReason.None).closedWith<ChatClose>())
    }

    @Test
    fun aCloseOfThePeersProtocolStackIsNotAnAppCode() {
        // Even when its number is one the app has: 1 is INTERNAL_ERROR to QUIC, UserLeft to the chat.
        assertSame(PeerSaid.NoClose, End.PeerClosed(Stack(1), PeerReason.None).closedWith<ChatClose>())
    }

    @Test
    fun aCodeTypeThatIsNoEnumDecidesByItsOwnLookup() {
        val said = closedBy(2).closedWith { wire -> ChatClose.entries.firstOrNull { it.code == wire } }
        assertSame(ChatClose.TooManyMessages, assertIs<PeerSaid.Known<ChatClose>>(said).code)
    }

    @Test
    fun theWireIsTheCode() {
        assertEquals(2L, ChatClose.TooManyMessages.wire)
        assertEquals("TooManyMessages", ChatClose.TooManyMessages.name)
    }

    @Test
    fun aCodeOutsideWhatTheWireCarriesIsRefusedWithItsNumber() {
        assertEquals(2L, ChatClose.TooManyMessages.checkedTo(UInt.MAX_VALUE.toLong()))
        assertEquals(1L shl 40, assertFailsWith<CodeOutOfRange> { ChatClose.Huge.checkedTo(UInt.MAX_VALUE.toLong()) }.wire)
        assertEquals(1L shl 40, ChatClose.Huge.checkedTo(RawCode.MAX))
    }
}
