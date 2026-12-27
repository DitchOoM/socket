package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that the message types keep their promises in the compiler (DS2, DS3, DS5): a [com.ditchoom.io.message.MessageLink] cannot be
 * made of, or driven as, a byte-only link; a lossy channel has no byte-stream view; and a parameter that wants reliable messages
 * refuses a lossy channel. Each refusal has a control that compiles, so a refusal is the type's and not a typo's.
 */
class MessageTypesDoNotCompileTest {
    private val prelude =
        "@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class, " +
            "com.ditchoom.sansio.EngineApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)\n" +
            "package probe\nimport com.ditchoom.io.*\nimport com.ditchoom.io.message.*\nimport com.ditchoom.io.datagram.*\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("fun f(l: MessageLink): ByteLink = l.asBytes()\n")
        compiles("fun f(l: MessageLink): MessageLink = l\n")
        compiles("fun <K, C : StreamCode> f(c: MessageChannel<K, C>, k: K) = c.asStream(k)\n")
        compiles("fun <K> f(c: MessageIn<K>) = c.maxMessage\n")
        compiles("fun f(c: LossyChannel) = c.send(com.ditchoom.buffer.ReadBuffer.EMPTY_BUFFER)\n")
        compiles("suspend fun f(c: LossyChannel) = c.receive { it.payload.remaining }\n")
        compiles(
            "fun <K, C : StreamCode> take(c: MessageChannel<K, C>) = c\nfun <K, C : StreamCode> f(c: MessageChannel<K, C>) = take(c)\n",
        )
    }

    @Test
    fun aByteLinkIsNotAMessageLink() {
        refused("fun f(l: ByteLink): MessageLink = l\n")
    }

    @Test
    fun aMessageLinkIsNotAByteLinkUntilItDropsItsBoundaries() {
        refused("fun f(l: MessageLink): ByteLink = l\n")
    }

    @Test
    fun aByteLinkHasNoBoundariesToDrop() {
        refused("fun f(l: ByteLink) = l.asBytes()\n")
    }

    @Test
    fun aFunctionThatNeedsMessagesRefusesAByteLink() {
        refused("fun needsMessages(l: MessageLink) = l\nfun f(l: ByteLink) = needsMessages(l)\n")
    }

    @Test
    fun aLossyReceiveHasNoPeerAndIsNotADatagramReceiver() {
        refused("suspend fun f(c: LossyChannel) = c.receive { it.peer }\n")
        refused("fun f(c: LossyChannel): DatagramReceiver = c\n")
    }

    @Test
    fun aLossyChannelHasNoStreamView() {
        refused("fun f(c: LossyChannel) = c.asStream(Unit)\n")
    }

    @Test
    fun aLossyChannelIsNotAMessageChannelNorTheOtherWayRound() {
        refused("fun <K, C : StreamCode> f(c: LossyChannel): MessageChannel<K, C> = c\n")
        refused("fun <K, C : StreamCode> f(c: MessageChannel<K, C>): LossyChannel = c\n")
    }

    @Test
    fun aMessageParameterRefusesALossyChannel() {
        refused(
            "fun <K, C : StreamCode> needsReliable(c: MessageChannel<K, C>) = c\nfun f(c: LossyChannel) = needsReliable<Unit, NoCode>(c)\n",
        )
        refused("fun <K> receivesMessages(c: MessageIn<K>) = c\nfun f(c: LossyChannel) = receivesMessages<Unit>(c)\n")
    }

    @Test
    fun aLossyChannelHasNoMessageSendOrBoundaries() {
        refused("suspend fun f(c: LossyChannel) = c.send(Unit, com.ditchoom.buffer.ReadBuffer.EMPTY_BUFFER)\n")
        refused("suspend fun f(c: LossyChannel) = c.closeWrite()\n")
    }
}
