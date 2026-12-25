package com.ditchoom.http.h3.client

import com.ditchoom.http.testkit.client.EarlyAnswerContract
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test

/** The early-answer rows every HTTP version shares, run against the HTTP/3 connection client on virtual time. */
class EarlyAnswerContractTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val contract = EarlyAnswerContract(H3EarlyAnswerRig())

    @Test
    fun anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent() =
        recordedTest {
            contract.anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent()
        }

    @Test
    fun anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed() =
        recordedTest {
            contract.anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed()
        }

    @Test
    fun anErrorAnswerAfterTheLastPieceChangesNothing() =
        recordedTest {
            contract.anErrorAnswerAfterTheLastPieceChangesNothing()
        }

    @Test
    fun aSuccessAnswerWhileAWriteWaitsKeepsSending() =
        recordedTest {
            contract.aSuccessAnswerWhileAWriteWaitsKeepsSending()
        }

    @Test
    fun aRedirectWhileAWriteWaitsKeepsSendingToo() =
        recordedTest {
            contract.aRedirectWhileAWriteWaitsKeepsSendingToo()
        }

    @Test
    fun theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() =
        recordedTest {
            contract.theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded()
        }

    @Test
    fun aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall() =
        recordedTest {
            contract.aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall()
        }

    @Test
    fun aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall() =
        recordedTest {
            contract.aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall()
        }

    @Test
    fun theContentSenderIsToldTheStopAndIsNeverCancelled() =
        recordedTest {
            contract.theContentSenderIsToldTheStopAndIsNeverCancelled()
        }

    @Test
    fun aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() =
        recordedTest {
            contract.aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd()
        }
}
