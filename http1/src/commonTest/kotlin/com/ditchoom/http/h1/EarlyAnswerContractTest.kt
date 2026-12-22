package com.ditchoom.http.h1

import com.ditchoom.http.testkit.client.EarlyAnswerContract
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** The early-answer rows every HTTP version shares, run against the HTTP/1.1 machine client on virtual time. */
class EarlyAnswerContractTest {
    private val contract = EarlyAnswerContract(H1EarlyAnswerRig())

    @Test
    fun anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent() =
        runTest {
            contract.anErrorAnswerWhileAWriteWaitsIsTheAppsAtOnceAndNoMoreContentIsSent()
        }

    @Test
    fun anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed() =
        runTest {
            contract.anErrorAnswerInTheSameTurnAsTheLastPieceStopsBeforeItIsFramed()
        }

    @Test
    fun anErrorAnswerAfterTheLastPieceChangesNothing() =
        runTest {
            contract.anErrorAnswerAfterTheLastPieceChangesNothing()
        }

    @Test
    fun aSuccessAnswerWhileAWriteWaitsKeepsSending() =
        runTest {
            contract.aSuccessAnswerWhileAWriteWaitsKeepsSending()
        }

    @Test
    fun aRedirectWhileAWriteWaitsKeepsSendingToo() =
        runTest {
            contract.aRedirectWhileAWriteWaitsKeepsSendingToo()
        }

    @Test
    fun theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded() =
        runTest {
            contract.theAnswerIsReadWholeBeforeTheStreamOrConnectionIsEnded()
        }

    @Test
    fun aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall() =
        runTest {
            contract.aServerStopAfterACompleteErrorAnswerIsASuccessOfTheCall()
        }

    @Test
    fun aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall() =
        runTest {
            contract.aServerStopAfterACompleteSuccessAnswerIsASuccessOfTheCall()
        }

    @Test
    fun theContentSenderIsToldTheStopAndIsNeverCancelled() =
        runTest {
            contract.theContentSenderIsToldTheStopAndIsNeverCancelled()
        }

    @Test
    fun aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd() =
        runTest {
            contract.aServerStopOnASuccessAnswerIsToldToTheSenderAsTheirEnd()
        }
}
