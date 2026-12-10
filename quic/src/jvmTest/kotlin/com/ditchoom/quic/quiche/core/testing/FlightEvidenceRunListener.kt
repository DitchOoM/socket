package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.testkit.flight.EvidenceWritten
import com.ditchoom.testkit.flight.TestFlights
import com.ditchoom.testkit.flight.TestName
import org.junit.runner.Description
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener

/**
 * [FlightEvidenceListener] for runners that report through JUnit 4's [RunListener] (Android instrumentation, which finds
 * it by the `listener` instrumentation argument): a failing test writes its connections' flight recordings and names the
 * files on its error stream.
 */
class FlightEvidenceRunListener : RunListener() {
    override fun testStarted(description: Description) {
        TestFlights.begin()
    }

    override fun testFailure(failure: Failure) {
        val written = TestFlights.failed(TestName(failure.description.testClass.simpleName, failure.description.methodName))
        if (written !is EvidenceWritten.NoConnections) System.err.println("test failed\n" + written.note)
    }

    /** After a failure the recordings are already written and nothing is kept, so this releases nothing. */
    override fun testFinished(description: Description) = TestFlights.passed()
}
