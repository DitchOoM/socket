@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client.contract

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.testkit.client.HttpClientContract
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** Every row of the client contract through the public client, on a link the test plays the server on: one class for each version. */
abstract class ScriptedClientContract(
    private val version: HttpVersion,
) {
    private fun row(run: suspend HttpClientContract.() -> Unit) = runTest { HttpClientContract(ScriptedClientRig(version, this)).run() }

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

    @Test
    fun anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent() =
        row {
            earlyAnswer.anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent()
        }

    @Test
    fun anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed() =
        row {
            earlyAnswer.anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed()
        }

    @Test
    fun anErrorAnswerAfterTheLastPieceChangesNothing() = row { earlyAnswer.anErrorAnswerAfterTheLastPieceChangesNothing() }

    @Test
    fun aSuccessAnswerWhileAWriteWaitsKeepsSending() = row { earlyAnswer.aSuccessAnswerWhileAWriteWaitsKeepsSending() }

    @Test
    fun aRedirectWhileAWriteWaitsKeepsSendingToo() = row { earlyAnswer.aRedirectWhileAWriteWaitsKeepsSendingToo() }

    @Test
    fun theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() =
        row { earlyAnswer.theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() }

    @Test
    fun aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall() =
        row {
            earlyAnswer.aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall()
        }

    @Test
    fun aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall() =
        row {
            earlyAnswer.aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall()
        }

    @Test
    fun theContentSenderIsToldTheStopAndIsNeverCancelled() = row { earlyAnswer.theContentSenderIsToldTheStopAndIsNeverCancelled() }

    @Test
    fun aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() =
        row { earlyAnswer.aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() }
}

class Http11ClientContractTest : ScriptedClientContract(HttpVersion.Http11)

class Http2ClientContractTest : ScriptedClientContract(HttpVersion.Http2)
