package com.ditchoom.http.serving

import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.testkit.server.Heard
import com.ditchoom.http.testkit.server.HttpServerContract
import com.ditchoom.http.testkit.server.ServerClient
import com.ditchoom.http.testkit.server.ServerRig
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** One HTTP version's client over loopback TCP, and what that version calls the ends of an exchange. */
internal interface VersionClient {
    val version: HttpVersion
    val internalErrorCode: Long
    val cancelCode: Long

    /** A client on [owner] of the server at [port]; [length] hears the Content-Length of each head it reads, or null. */
    suspend fun on(
        owner: ConnectionScope,
        port: Port,
        length: (String?) -> Unit,
    ): ServerClient
}

/** Binds a server for [handler] on the owner, over loopback TCP, and serves it in the background. */
internal typealias Served = suspend ConnectionScope.(handler: suspend ServerExchange.() -> Responded) -> Port

/** The server [served] makes and [client] on it, while each of [beside] has a request of its own under way at the same server, from the row's start to its end. */
internal class VersionRig(
    private val client: VersionClient,
    private val beside: List<VersionClient> = emptyList(),
    private val served: Served,
) : ServerRig {
    /** The Content-Length of the last head the client heard, or null. */
    var lastContentLength: String? = null

    override val version: HttpVersion get() = client.version
    override val internalErrorCode: Long get() = client.internalErrorCode
    override val cancelCode: Long get() = client.cancelCode
    override val memory: BufferFactory = BufferFactory.managed()
    override val clock: Clock get() = TransportConfig.Default.clock

    override suspend fun <T> serving(
        onRequest: suspend ServerExchange.() -> Responded,
        block: suspend ServerClient.() -> T,
    ): T {
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.leaked())
        val over = CompletableDeferred<Unit>()
        try {
            val port =
                owner.served {
                    if (request.head.target.text == BESIDE) {
                        respond(Status.Ok, Fields.Empty) {
                            write { writeText("${request.head.version} ") }.fold({}, { fail("not written: $it") })
                            over.await()
                            write { writeText("to its end") }.fold({}, { fail("not written: $it") })
                        }
                    } else {
                        onRequest()
                    }
                }
            val row = client.on(owner, port) { lastContentLength = it }
            return beside(owner, port, 0) { row.block().also { over.complete(Unit) } }
        } finally {
            over.complete(Unit)
            owner.shutdown().let { }
        }
    }

    private suspend fun <T> beside(
        owner: ConnectionScope,
        port: Port,
        at: Int,
        block: suspend () -> T,
    ): T {
        if (at == beside.size) return block()
        val other = beside[at]
        return other.on(owner, port) { }.unread(BESIDE) {
            val value = beside(owner, port, at + 1, block)
            assertEquals(Heard.Answer(200, "${other.version} to its end"), read())
            value
        }
    }

    private companion object {
        const val BESIDE = "/beside"
    }
}

/** The server contract ([HttpServerContract]) as one table of tests, which each version of this module's servers runs whole: they cannot drift. */
abstract class ServerContractRows internal constructor(
    private val rig: VersionRig,
) {
    private fun contract(block: suspend HttpServerContract.() -> Unit) =
        runTest {
            withContext(Dispatchers.Default) { withTimeout(30.seconds) { HttpServerContract(rig).block() } }
        }

    @Test fun aWholeAnswerIsSentAndSaysHowManyBytesWentOut() = contract { aWholeAnswerIsSentAndSaysHowManyBytesWentOut() }

    @Test fun aHeadOnlyAnswerEndsTheResponseWithItsHead() = contract { aHeadOnlyAnswerEndsTheResponseWithItsHead() }

    @Test fun aStreamedAnswerIsEndedByTheReturnOfItsBlock() = contract { aStreamedAnswerIsEndedByTheReturnOfItsBlock() }

    @Test fun aStreamedAnswerThatEndsWithAQueuedMessageIsComplete() = contract { aStreamedAnswerThatEndsWithAQueuedMessageIsComplete() }

    @Test fun aRequestsContentReachesItsHandler() = contract { aRequestsContentReachesItsHandler() }

    @Test fun theRequestsHeadIsWhatTheClientSent() = contract { theRequestsHeadIsWhatTheClientSent() }

    @Test fun aSecondAnswerIsRefusedAndTheFirstOneStands() = contract { aSecondAnswerIsRefusedAndTheFirstOneStands() }

    @Test fun trailersEndTheResponseAfterItsBody() = contract { trailersEndTheResponseAfterItsBody() }

    @Test fun aHandlerThatThrewEndsOnlyItsOwnExchange() = contract { aHandlerThatThrewEndsOnlyItsOwnExchange() }

    @Test fun anInterimHeadIsWrittenBeforeTheFinalAnswer() = contract { anInterimHeadIsWrittenBeforeTheFinalAnswer() }

    @Test fun anInterimHeadAfterTheAnswerIsRefused() = contract { anInterimHeadAfterTheAnswerIsRefused() }

    @Test fun anAnswerNeedsOnlyItsStatus() = contract { anAnswerNeedsOnlyItsStatus() }

    @Test fun aFinalStatusIsNotAnInterimHead() = contract { aFinalStatusIsNotAnInterimHead() }

    @Test fun aHeadRequestRunsItsHandlerAndItsContentIsDropped() = contract { aHeadRequestRunsItsHandlerAndItsContentIsDropped() }

    @Test fun aHeadRequestsStreamedWritesAreTakenAndDropped() = contract { aHeadRequestsStreamedWritesAreTakenAndDropped() }

    @Test fun contentGivenToAStatusWithoutContentIsRefused() = contract { contentGivenToAStatusWithoutContentIsRefused() }

    @Test fun contentWrittenToAStatusWithoutContentFailsItsWrite() = contract { contentWrittenToAStatusWithoutContentFailsItsWrite() }

    @Test fun everyWriteIntoTheAnswerLeavesItsBufferAtItsLimit() = contract { everyWriteIntoTheAnswerLeavesItsBufferAtItsLimit() }

    @Test fun everyCopyIntoTheAnswerMovesEachByteOnce() = contract { everyCopyIntoTheAnswerMovesEachByteOnce() }

    @Test fun whatIsDroppedOfAnAnswerToAHeadRequestWasTaken() = contract { whatIsDroppedOfAnAnswerToAHeadRequestWasTaken() }

    @Test fun aWriteTheAnswerRefusesLeavesItsBufferAsItWas() = contract { aWriteTheAnswerRefusesLeavesItsBufferAsItWas() }

    @Test fun whatAReadOfTheRequestLeavesIsTheNextReads() = contract { whatAReadOfTheRequestLeavesIsTheNextReads() }

    @Test fun aCopyIntoTheAnswerSendsEveryByteOnce() = contract { aCopyIntoTheAnswerSendsEveryByteOnce() }

    @Test fun aCopyOfTheRequestIntoTheAnswerEchoesItOnce() = contract { aCopyOfTheRequestIntoTheAnswerEchoesItOnce() }

    @Test fun aCopyIntoTheAnswerToAHeadRequestRunsToItsEnd() = contract { aCopyIntoTheAnswerToAHeadRequestRunsToItsEnd() }

    @Test fun aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() = contract { aFinishBehindAWriteThatStillWaitsComesAfterAllOfIt() }

    @Test fun aFinishAfterACancelledWriteNeverEndsAPartOfAnAnswer() = contract { aFinishAfterACancelledWriteNeverEndsAPartOfAnAnswer() }

    @Test fun aWriteCancelledBehindAnotherLeavesNothingOfItself() = contract { aWriteCancelledBehindAnotherLeavesNothingOfItself() }

    @Test fun twoLongWritesDoNotMix() = contract { twoLongWritesDoNotMix() }

    @Test fun aHeadRequestsAnswerHasTheContentLengthItsContentWouldHave() =
        contract {
            rig.lastContentLength = null
            val content = rig.memory.allocate(5.bytes)
            content.writeText("hello", Utf8.Strict)
            content.resetForRead()
            rig.serving({ respond(ResponseHead(Status.Ok, rig.version, Fields.Empty), content) }) {
                call(Method.Head, "/length")
            }
            assertEquals("5", rig.lastContentLength)
        }
}
