@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.testkit.client.CallScript
import com.ditchoom.http.testkit.client.HttpClientContract
import com.ditchoom.io.testkit.contract.ByteInContract
import com.ditchoom.testshared.longestRowOfReads
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The call rows of the client contract through the public client and whole connections: sockets on both sides, a server that answers a script. */
abstract class NetworkClientContract(
    private val version: HttpVersion,
) {
    internal abstract fun row(run: suspend HttpClientContract.() -> Unit): kotlinx.coroutines.test.TestResult

    internal fun contract(net: ScriptNet) = HttpClientContract(NetworkClientRig(version, net))

    @Test
    fun aCallHearsTheFinalHeadAndTheWholeBody() = row { aCallHearsTheFinalHeadAndTheWholeBody() }

    @Test
    fun anErrorStatusIsAnAnswerLikeAnyOther() = row { anErrorStatusIsAnAnswerLikeAnyOther() }

    @Test
    fun aRequestBodyReachesThePeerWhole() = row { aRequestBodyReachesThePeerWhole() }

    internal abstract fun bytes(run: suspend NetworkClientRig.() -> Unit): kotlinx.coroutines.test.TestResult

    /** The content of a request is a [com.ditchoom.io.ByteOut] as any other. */
    @Test
    fun everyWriteOfARequestsContentLeavesItsBufferAtItsLimit() = bytes { sendingContent { everyWriteLeavesItsBufferAtItsLimit() } }

    @Test
    fun everyCopyIntoARequestsContentMovesEachByteOnce() = bytes { sendingContent { everyCopyMovesEachByteOnce() } }

    /** The body of an answer is a [com.ditchoom.io.ByteIn] as any other. */
    @Test
    fun whatAReadOfABodyLeavesIsTheNextReads() =
        bytes {
            val body = List(40) { "piece $it of the body, which is read in parts; " }
            lendingBody(CallScript(body = body)) { ByteInContract(this).whatABlockLeavesIsTheNextReads(body.joinToString("")) }
        }

    @Test
    fun interimHeadsComeBeforeTheFinalOneAndAreNotIt() = row { interimHeadsComeBeforeTheFinalOneAndAreNotIt() }

    @Test
    fun trailersComeAfterTheBodyWithTheEnd() = row { trailersComeAfterTheBodyWithTheEnd() }

    @Test
    fun aResponseWithNoTrailersEndsWithNone() = row { aResponseWithNoTrailersEndsWithNone() }

    @Test
    fun aResponseCutPartWayKeepsItsHeadAndIsNotWhole() = row { aResponseCutPartWayKeepsItsHeadAndIsNotWhole() }
}

/** On the test's own network, in virtual time. */
abstract class FakeNetworkClientContract(
    private val version: HttpVersion,
) : NetworkClientContract(version) {
    override fun row(run: suspend HttpClientContract.() -> Unit) = runTest { contract(ScriptNet.Fake(this)).run() }

    override fun bytes(run: suspend NetworkClientRig.() -> Unit) = runTest { NetworkClientRig(version, ScriptNet.Fake(this)).run() }

    /**
     * The writer still has something to do after its last byte: a second of the network's time, which passes only once nothing else can happen.
     * An answer that did not wait for it would be here by then, and would have ended the call and its writer.
     */
    @Test
    fun theServerAnswersOnlyOnceTheWriterIsDone() =
        runTest {
            NetworkClientRig(version, ScriptNet.Fake(this)).sendingContent { everyCopyMovesEachByteOnce().also { delay(1.seconds) } }
        }

    @Test
    fun aReaderOfContentThatIsHereGivesItsThreadUp() =
        runTest {
            val total = 1000
            val served = CallScript(body = listOf("x".repeat(total)))
            val longest = NetworkClientRig(version, ScriptNet.Fake(this)).lendingBody(served) { longestRowOfReads(total) }
            assertTrue(longest <= 64, "$longest reads in a row with no turn for the others")
        }
}

class Http11OnFakeNetworkContractTest : FakeNetworkClientContract(HttpVersion.Http11)

class Http2OnFakeNetworkContractTest : FakeNetworkClientContract(HttpVersion.Http2)
