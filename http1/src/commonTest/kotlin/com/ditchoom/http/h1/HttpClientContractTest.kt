package com.ditchoom.http.h1

import com.ditchoom.http.testkit.client.HttpClientContract
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** The call rows every HTTP version shares, run against the HTTP/1.1 machine client through its lane. */
class HttpClientContractTest {
    private val contract = HttpClientContract(H1EarlyAnswerRig())

    @Test
    fun aCallHearsTheFinalHeadAndTheWholeBody() = runTest { contract.aCallHearsTheFinalHeadAndTheWholeBody() }

    @Test
    fun anErrorStatusIsAnAnswerLikeAnyOther() = runTest { contract.anErrorStatusIsAnAnswerLikeAnyOther() }

    @Test
    fun aRequestBodyReachesThePeerWhole() = runTest { contract.aRequestBodyReachesThePeerWhole() }

    @Test
    fun interimHeadsComeBeforeTheFinalOneAndAreNotIt() = runTest { contract.interimHeadsComeBeforeTheFinalOneAndAreNotIt() }

    @Test
    fun trailersComeAfterTheBodyWithTheEnd() = runTest { contract.trailersComeAfterTheBodyWithTheEnd() }

    @Test
    fun aResponseWithNoTrailersEndsWithNone() = runTest { contract.aResponseWithNoTrailersEndsWithNone() }

    @Test
    fun aResponseCutPartWayKeepsItsHeadAndIsNotWhole() = runTest { contract.aResponseCutPartWayKeepsItsHeadAndIsNotWhole() }
}
