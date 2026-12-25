package com.ditchoom.http.h3.client

import com.ditchoom.http.testkit.client.HttpClientContract
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test

/** The call rows and the early-answer rows every HTTP version shares, run against the HTTP/3 lane on virtual time. */
class HttpClientContractTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val contract = HttpClientContract(H3ClientRig())

    @Test
    fun aCallHearsTheFinalHeadAndTheWholeBody() = recordedTest { contract.aCallHearsTheFinalHeadAndTheWholeBody() }

    @Test
    fun anErrorStatusIsAnAnswerLikeAnyOther() = recordedTest { contract.anErrorStatusIsAnAnswerLikeAnyOther() }

    @Test
    fun aRequestBodyReachesThePeerWhole() = recordedTest { contract.aRequestBodyReachesThePeerWhole() }

    @Test
    fun interimHeadsComeBeforeTheFinalOneAndAreNotIt() = recordedTest { contract.interimHeadsComeBeforeTheFinalOneAndAreNotIt() }

    @Test
    fun trailersComeAfterTheBodyWithTheEnd() = recordedTest { contract.trailersComeAfterTheBodyWithTheEnd() }

    @Test
    fun aResponseWithNoTrailersEndsWithNone() = recordedTest { contract.aResponseWithNoTrailersEndsWithNone() }

    @Test
    fun aResponseCutPartWayKeepsItsHeadAndIsNotWhole() = recordedTest { contract.aResponseCutPartWayKeepsItsHeadAndIsNotWhole() }

    @Test
    fun anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent() =
        recordedTest { contract.earlyAnswer.anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent() }

    @Test
    fun anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed() =
        recordedTest { contract.earlyAnswer.anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed() }

    @Test
    fun anErrorAnswerAfterTheLastPieceChangesNothing() =
        recordedTest { contract.earlyAnswer.anErrorAnswerAfterTheLastPieceChangesNothing() }

    @Test
    fun aSuccessAnswerWhileAWriteWaitsKeepsSending() = recordedTest { contract.earlyAnswer.aSuccessAnswerWhileAWriteWaitsKeepsSending() }

    @Test
    fun aRedirectWhileAWriteWaitsKeepsSendingToo() = recordedTest { contract.earlyAnswer.aRedirectWhileAWriteWaitsKeepsSendingToo() }

    @Test
    fun theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() =
        recordedTest { contract.earlyAnswer.theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() }

    @Test
    fun aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall() =
        recordedTest { contract.earlyAnswer.aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall() }

    @Test
    fun aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall() =
        recordedTest { contract.earlyAnswer.aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall() }

    @Test
    fun theContentSenderIsToldTheStopAndIsNeverCancelled() =
        recordedTest { contract.earlyAnswer.theContentSenderIsToldTheStopAndIsNeverCancelled() }

    @Test
    fun aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() =
        recordedTest { contract.earlyAnswer.aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() }
}
