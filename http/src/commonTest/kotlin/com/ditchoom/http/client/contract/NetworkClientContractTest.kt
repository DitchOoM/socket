@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.testkit.client.HttpClientContract
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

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
    version: HttpVersion,
) : NetworkClientContract(version) {
    override fun row(run: suspend HttpClientContract.() -> Unit) = runTest { contract(ScriptNet.Fake(this)).run() }
}

class Http11OnFakeNetworkContractTest : FakeNetworkClientContract(HttpVersion.Http11)

class Http2OnFakeNetworkContractTest : FakeNetworkClientContract(HttpVersion.Http2)
