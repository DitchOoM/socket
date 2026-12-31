package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.StreamCode
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.LossyChannel
import com.ditchoom.io.message.MessageChannel
import com.ditchoom.io.message.MessageEnd
import com.ditchoom.io.message.MessageIn
import com.ditchoom.io.message.ReceivedMessage
import com.ditchoom.io.message.readAll
import com.ditchoom.io.message.readEach
import com.ditchoom.io.message.receive
import com.ditchoom.io.message.send
import com.ditchoom.io.message.sendPieces
import com.ditchoom.io.testkit.JupiterTest
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Two ends of one reliable message channel of a carrier whose kinds are [K] and whose reset codes are [C]; [kind] is one kind, [code] makes a code. */
class MessagePair<K, C : StreamCode>(
    val left: MessageChannel<K, C>,
    val right: MessageChannel<K, C>,
    val kind: K,
    val code: (Long) -> C,
)

/**
 * As [MessagePair], with a limit: [right] accepts messages of at most [limit] bytes and advertises that to [left] as its `peerMax`;
 * [sendPastLimit] makes [left] deliver [ReadBuffer] to it anyway, as a peer that ignored the advertised limit would.
 */
class LimitedMessagePair<K, C : StreamCode>(
    val left: MessageChannel<K, C>,
    val right: MessageChannel<K, C>,
    val kind: K,
    val limit: Long,
    val code: (Long) -> C,
    val sendPastLimit: suspend (ReadBuffer) -> Unit,
)

/** Two ends of one lossy channel; [capacity] sends fit before the next is dropped as full, and [sever] takes the path away. */
class LossyPair(
    val left: LossyChannel,
    val right: LossyChannel,
    val capacity: Int,
    val sever: () -> Unit,
)

internal class SeenPiece(
    val text: String,
    val boundary: Boundary,
)

internal class SeenMessage<K>(
    val kind: K,
    val pieces: List<SeenPiece>,
    val end: MessageEnd,
)

/** Receives the next message piece by piece. */
internal suspend fun <K> MessageIn<K>.seeNext(): Outcome<SeenMessage<K>, Failure> =
    receive {
        val kind = kind
        val seen = ArrayList<SeenPiece>()
        val end = readEach { boundary -> seen += SeenPiece(readString(), boundary) }
        SeenMessage(kind, seen, end)
    }

internal fun <K> Outcome<SeenMessage<K>, Failure>.mustSee(): SeenMessage<K> =
    fold({
        it
    }, { throw AssertionError("expected a message, the channel answered $it") })

internal fun text(of: String): ReadBuffer {
    val buffer = BufferFactory.Default.allocate(of.length.bytes)
    buffer.writeText(of)
    buffer.resetForRead()
    return buffer
}

/**
 * What every reliable message channel does, whatever the carrier: a WebSocket, a data channel.
 *
 * - a message arrives whole, in order, with its kind; the empty message is one;
 * - a message sent in pieces arrives as pieces, `More` then `End`, and reads `Whole`;
 * - a message the channel's end cuts reads `Cut` with that end, the pieces before it a prefix, and every later read the same end;
 * - the rest of a message the reader did not read is skipped;
 * - the message and its pieces are lent: used after the block they throw `LentAfterScope`, and `readAll` keeps them;
 * - the caller's buffer is borrowed: its position moves past what was sent and it stays the caller's;
 * - a sender that throws mid-message leaves a message the reader sees cut.
 *
 * Runs under JUnit 4 and JUnit 5 alike, as the other contract kits. Each engine subclasses it once with its own factory.
 */
@OptIn(ExperimentalIoApi::class)
abstract class MessageChannelContract<K, C : StreamCode>(
    private val factory: ContractFactory<MessagePair<K, C>>,
) {
    @Test
    @JupiterTest
    fun aMessageArrivesWholeWithItsKind() =
        runTest {
            val pair = factory.create()
            pair.left.send(pair.kind, text("hello")).mustSucceed()
            val seen = pair.right.seeNext().mustSee()
            assertEquals(pair.kind, seen.kind)
            assertEquals(listOf("hello"), seen.pieces.map { it.text })
            assertEquals(listOf(Boundary.End), seen.pieces.map { it.boundary })
            assertSame(MessageEnd.Whole, seen.end)
        }

    @Test
    @JupiterTest
    fun theEmptyMessageIsAMessage() =
        runTest {
            val pair = factory.create()
            pair.left.send(pair.kind, text("")).mustSucceed()
            pair.left.send(pair.kind, text("next")).mustSucceed()
            val first = pair.right.seeNext().mustSee()
            assertSame(MessageEnd.Whole, first.end)
            assertEquals(0, first.pieces.sumOf { it.text.length })
            assertEquals(
                "next",
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
        }

    @Test
    @JupiterTest
    fun messagesStayApartAndInOrder() =
        runTest {
            val pair = factory.create()
            pair.left.send(pair.kind, text("one")).mustSucceed()
            pair.left.send(pair.kind, text("two")).mustSucceed()
            pair.left.send(pair.kind, text("three")).mustSucceed()
            val got =
                List(3) {
                    pair.right
                        .seeNext()
                        .mustSee()
                        .pieces
                        .joinToString("") { it.text }
                }
            assertEquals(listOf("one", "two", "three"), got)
        }

    @Test
    @JupiterTest
    fun aMessageSentInPiecesArrivesAsMoreThenEnd() =
        runTest {
            val pair = factory.create()
            pair.left
                .sendPieces(pair.kind) {
                    more(text("frag")).mustSucceed()
                    more(text("men")).mustSucceed()
                    end(text("ted")).mustSucceed()
                }.mustSucceed()
            val seen = pair.right.seeNext().mustSee()
            assertEquals(listOf(Boundary.More, Boundary.More, Boundary.End), seen.pieces.map { it.boundary })
            assertEquals("fragmented", seen.pieces.joinToString("") { it.text })
            assertSame(MessageEnd.Whole, seen.end)
        }

    @Test
    @JupiterTest
    fun aPiecesBodyThatSendsNoLastPieceEndsTheMessageWhole() =
        runTest {
            val pair = factory.create()
            pair.left.sendPieces(pair.kind) { more(text("open")).mustSucceed() }.mustSucceed()
            val seen = pair.right.seeNext().mustSee()
            assertSame(MessageEnd.Whole, seen.end)
            assertEquals("open", seen.pieces.joinToString("") { it.text })
            assertEquals(Boundary.End, seen.pieces.last().boundary)
        }

    @Test
    @JupiterTest
    fun readAllKeepsTheWholeMessageAcrossPieces() =
        runTest {
            val pair = factory.create()
            pair.left
                .sendPieces(pair.kind) {
                    more(text("keep ")).mustSucceed()
                    end(text("me")).mustSucceed()
                }.mustSucceed()
            val kept = pair.right.receive { readAll() }.fold({ it }, { throw AssertionError("receive answered $it") })
            val whole = kept.fold({ it }, { throw AssertionError("readAll answered $it") })
            assertEquals("keep me", whole.readText(whole.remaining()))
        }

    @Test
    @JupiterTest
    fun theRestOfAMessageTheBlockDidNotReadIsSkipped() =
        runTest {
            val pair = factory.create()
            pair.left
                .sendPieces(pair.kind) {
                    more(text("a")).mustSucceed()
                    more(text("b")).mustSucceed()
                    end(text("c")).mustSucceed()
                }.mustSucceed()
            pair.left.send(pair.kind, text("next")).mustSucceed()
            pair.right.receive { Unit }.mustSucceed()
            assertEquals(
                "next",
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
        }

    @Test
    @JupiterTest
    fun aResetMidMessageCutsItWithThePeersReset() =
        runTest {
            val pair = factory.create()
            val code = pair.code(7)
            val reading = async { pair.right.seeNext() }
            pair.left
                .sendPieces(pair.kind) {
                    more(text("cut")).mustSucceed()
                    yield()
                    pair.left.reset(code)
                }.failureOrFail()
            val seen = reading.await().mustSee()
            assertEquals(listOf("cut"), seen.pieces.map { it.text })
            val cut = assertIs<MessageEnd.Cut>(seen.end)
            val reset = assertIs<End.PeerReset>(cut.end)
            assertEquals(code.end, reset.code)
            val later = assertIs<End.PeerReset>(pair.right.seeNext().failureOrFail())
            assertEquals(code.end, later.code)
        }

    @Test
    @JupiterTest
    fun theChannelEndingMidMessageCutsItAndEveryLaterReadAnswersTheEnd() =
        runTest {
            val pair = factory.create()
            val reading = async { pair.right.seeNext() }
            pair.left
                .sendPieces(pair.kind) {
                    more(text("start")).mustSucceed()
                    yield()
                    pair.left.closeWrite().mustSucceed()
                }.failureOrFail()
            val seen = reading.await().mustSee()
            assertEquals(listOf("start"), seen.pieces.map { it.text })
            assertSame(End.PeerFinished, assertIs<MessageEnd.Cut>(seen.end).end)
            assertSame(End.PeerFinished, pair.right.seeNext().failureOrFail())
        }

    @Test
    @JupiterTest
    fun readingAfterThePeerFinishedAnswersPeerFinished() =
        runTest {
            val pair = factory.create()
            pair.left.send(pair.kind, text("last")).mustSucceed()
            pair.left.closeWrite().mustSucceed()
            assertEquals(
                "last",
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
            assertSame(End.PeerFinished, pair.right.seeNext().failureOrFail())
        }

    @Test
    @JupiterTest
    fun sendsAfterCloseWriteFailWeFinishedAndTheOtherDirectionGoesOn() =
        runTest {
            val pair = factory.create()
            pair.left.closeWrite().mustSucceed()
            assertSame(End.WeFinished, pair.left.send(pair.kind, text("late")).failureOrFail())
            pair.right.send(pair.kind, text("still")).mustSucceed()
            assertEquals(
                "still",
                pair.left
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
        }

    @Test
    @JupiterTest
    fun theMessageAndItsPiecesAreLentOnlyForTheBlock() =
        runTest {
            val pair = factory.create()
            pair.left.send(pair.kind, text("lent")).mustSucceed()
            val messages = ArrayList<ReceivedMessage<K>>(1)
            val pieces = ArrayList<com.ditchoom.io.Lent>(1)
            pair.right
                .receive {
                    messages += this
                    readEach { pieces += this }
                }.mustSucceed()
            assertFailsWith<LentAfterScope> { messages.single().kind }
            assertFailsWith<LentAfterScope> { pieces.single().readString() }
        }

    @Test
    @JupiterTest
    fun theCallersBufferIsBorrowed() =
        runTest {
            val pair = factory.create()
            val payload = text("borrowed")
            pair.left.send(pair.kind, payload).mustSucceed()
            assertEquals(0, payload.remaining())
            // Still the caller's: usable again after a rewind, and not freed.
            payload.position(0)
            pair.left.send(pair.kind, payload).mustSucceed()
            assertEquals(
                "borrowed",
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
            assertEquals(
                "borrowed",
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
        }

    @Test
    @JupiterTest
    fun aSenderThatThrowsMidMessageLeavesAMessageTheReaderSeesCut() =
        runTest {
            val pair = factory.create()
            assertFailsWith<ContractSenderFailed> {
                pair.left.sendPieces(pair.kind) {
                    more(text("never whole")).mustSucceed()
                    throw ContractSenderFailed()
                }
            }
            pair.right.seeNext().fold({ message -> assertIs<MessageEnd.Cut>(message.end) }, { failure -> assertIs<End>(failure) })
        }
}

/** A sender that fails on purpose, to see what the reader makes of the message. */
class ContractSenderFailed : IllegalStateException("the sender failed on purpose")

/**
 * The limit of a message channel (RFC 8841 section 6): one value that is advertised and enforced.
 *
 * - a send over the peer's advertised maximum is refused `TooLarge` and nothing is sent, in one piece or built from pieces;
 * - a message at the maximum goes through;
 * - a peer that ignores the maximum has its message cut `Overrun` on our side, for good, and `readAll` answers the same.
 */
@OptIn(ExperimentalIoApi::class)
abstract class MessageLimitContract<K, C : StreamCode>(
    private val factory: ContractFactory<LimitedMessagePair<K, C>>,
) {
    @Test
    @JupiterTest
    fun aSendOverThePeersMaximumIsRefusedAndNothingIsSent() =
        runTest {
            val pair = factory.create()
            val big = text("x".repeat((pair.limit + 1).toInt()))
            val refused = pair.left.send(pair.kind, big).failureOrFail()
            val tooLarge = assertIs<TooLarge>(refused)
            assertEquals(pair.limit, tooLarge.max)
            assertEquals(pair.limit + 1, tooLarge.size)
            pair.left.send(pair.kind, text("ok")).mustSucceed()
            assertEquals(
                "ok",
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .single()
                    .text,
            )
        }

    @Test
    @JupiterTest
    fun aMessageBuiltFromPiecesIsRefusedWhereItGrowsPastTheMaximum() =
        runTest {
            val pair = factory.create()
            val half = "y".repeat((pair.limit / 2 + 1).toInt())
            val refused =
                pair.left.sendPieces(pair.kind) {
                    more(text(half)).mustSucceed()
                    assertIs<TooLarge>(more(text(half)).failureOrFail())
                }
            assertIs<TooLarge>(refused.failureOrFail())
        }

    @Test
    @JupiterTest
    fun aMessageAtTheMaximumGoesThrough() =
        runTest {
            val pair = factory.create()
            val exact = "z".repeat(pair.limit.toInt())
            pair.left.send(pair.kind, text(exact)).mustSucceed()
            assertEquals(
                exact,
                pair.right
                    .seeNext()
                    .mustSee()
                    .pieces
                    .joinToString("") { it.text },
            )
        }

    @Test
    @JupiterTest
    fun aPeerThatIgnoresTheMaximumHasItsMessageCutOverrunForGood() =
        runTest {
            val pair = factory.create()
            pair.sendPastLimit(text("w".repeat((pair.limit + 1).toInt())))
            val seen = pair.right.seeNext().mustSee()
            val cut = assertIs<MessageEnd.Cut>(seen.end)
            val overrun = assertIs<End.Overrun>(cut.end)
            assertEquals(Limit.MessageBytes, overrun.which)
            assertEquals(pair.limit, overrun.bound)
            assertIs<End.Overrun>(pair.right.seeNext().failureOrFail())
        }

    @Test
    @JupiterTest
    fun afterAnOverrunThePeerSeesTheChannelEndWithATypedReason() =
        runTest {
            val pair = factory.create()
            pair.sendPastLimit(text("u".repeat((pair.limit + 1).toInt())))
            val seen = pair.right.seeNext().mustSee()
            assertIs<MessageEnd.Cut>(seen.end)
            assertIs<End.PeerReset>(pair.left.seeNext().failureOrFail())
            val late = pair.left.send(pair.kind, text("late")).failureOrFail()
            assertIs<End.PeerReset>(late)
        }

    @Test
    @JupiterTest
    fun readAllAnswersOverrunForAMessageOverTheLimit() =
        runTest {
            val pair = factory.create()
            pair.sendPastLimit(text("v".repeat((pair.limit + 1).toInt())))
            val answer = pair.right.receive { readAll() }.fold({ it }, { throw AssertionError("receive answered $it") })
            assertIs<End.Overrun>(answer.failureOrFail())
        }
}

/**
 * What every lossy message channel does: the sends never wait and answer a typed result at once.
 *
 * - a send is `Sent` and the message arrives, its bytes lent for the block;
 * - a send over the channel's maximum is `Dropped.TooBig`, to a full queue `Dropped.Full`, to a gone path `Dropped.Unreachable`, and to a
 *   closed channel `Dropped.Closed`;
 * - the caller's buffer is borrowed: its position is where it was before the send;
 * - a closed channel ends the peer's receive `Closed`.
 */
@OptIn(ExperimentalIoApi::class)
abstract class LossyChannelContract(
    private val factory: ContractFactory<LossyPair>,
) {
    @Test
    @JupiterTest
    fun aSentMessageArrivesLent() =
        runTest {
            val pair = factory.create()
            assertSame(DatagramSend.Sent, pair.left.send(text("lossy")))
            val got = pair.right.receive { it.payload.readString() }
            assertEquals("lossy", assertIs<DatagramReceipt.Received<String>>(got).value)
        }

    @Test
    @JupiterTest
    fun theCallersPositionIsWhereItWasBeforeTheSend() =
        runTest {
            val pair = factory.create()
            val payload = text("again")
            assertSame(DatagramSend.Sent, pair.left.send(payload))
            assertEquals(0, payload.position())
            assertSame(DatagramSend.Sent, pair.left.send(payload))
        }

    @Test
    @JupiterTest
    fun aMessageOverTheMaximumIsDroppedTooBig() =
        runTest {
            val pair = factory.create()
            val big =
                text(
                    "b".repeat(
                        pair.left.maxPayload.inWholeBytes
                            .toInt() + 1,
                    ),
                )
            assertEquals(DatagramDrop.TooBig, assertIs<DatagramSend.Dropped>(pair.left.send(big)).reason)
        }

    @Test
    @JupiterTest
    fun aFullQueueDropsTheNextSendAsFull() =
        runTest {
            val pair = factory.create()
            repeat(pair.capacity) { assertSame(DatagramSend.Sent, pair.left.send(text("fill"))) }
            assertEquals(DatagramDrop.Full, assertIs<DatagramSend.Dropped>(pair.left.send(text("over"))).reason)
        }

    @Test
    @JupiterTest
    fun aSeveredPathDropsAsUnreachable() =
        runTest {
            val pair = factory.create()
            pair.sever()
            assertEquals(DatagramDrop.Unreachable, assertIs<DatagramSend.Dropped>(pair.left.send(text("gone"))).reason)
        }

    @Test
    @JupiterTest
    fun aClosedChannelDropsAsClosedAndEndsThePeersReceive() =
        runTest {
            val pair = factory.create()
            pair.left.close()
            assertEquals(DatagramDrop.Closed, assertIs<DatagramSend.Dropped>(pair.left.send(text("late"))).reason)
            assertIs<DatagramReceipt.Closed>(pair.right.receive { Unit })
        }

    @Test
    @JupiterTest
    fun theChannelsLabelIsTheOneItWasOpenedWith() =
        runTest {
            val pair = factory.create()
            assertEquals(pair.left.label, pair.right.label)
        }
}
