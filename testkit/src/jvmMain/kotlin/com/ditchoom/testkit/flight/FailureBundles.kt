@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Selection
import com.ditchoom.sansio.Sessions
import com.ditchoom.sansio.testkit.FailureRing
import com.ditchoom.tcp.Tcp
import com.ditchoom.trace.ParkedFlights
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.network.Network

/**
 * What a JVM test runner's listener calls so that every failed test leaves a bundle under `build/core-flight`, whatever layer it
 * tests and whether or not it opened a connection. A bundle is the failure with its stack, every thread's stack, the coroutines
 * alive, and the layer facts of the test's [FailureRing] (the TCP, UDP, scope, network and session facts of every config the
 * test opened connections with through its kit's `leaked()`/`evidenced()`), each file named in `manifest.jsonl`.
 *
 * Off where the task measures the production path (`-Dcore.flight.ring=off`: allocation and timing gates, Lincheck): no ring is
 * kept there, and a failure still writes its failure and thread files.
 */
object FailureBundles {
    /** The layers every module has: what a runner starts from; a module with more layers adds them with [keeping]. */
    val everyModulesLayers: Selection = Tcp.Debug + DatagramLayer.Debug + Scopes.Debug + Network.Debug + Sessions.Debug

    /** The layers the ring keeps, unless the task is one that measures the production path. */
    fun keeping(layers: Selection) {
        if (System.getProperty(RING_PROPERTY) != "off") FailureRing.keeping(layers)
    }

    /** A test begins: its connections' recordings are kept and its ring starts. */
    fun begin(test: TestName) {
        TestFlights.begin(test)
        FailureRing.begin()
    }

    /** The test passed or was skipped: what was kept is dropped. */
    fun passed() {
        FailureRing.end()
        TestFlights.passed()
    }

    /** [passed], for a runner whose later check may still name the test's connections; see [TestFlights.passedKeeping]. */
    fun passedKeeping(): ParkedFlights {
        FailureRing.end()
        return TestFlights.passedKeeping()
    }

    /** [test] failed with [failure]: its bundle is written, and the files are named in the answer. */
    fun failed(
        test: TestName,
        failure: Throwable,
    ): EvidenceWritten {
        val written = TestFlights.failed(test, failure, FailureRing.text())
        FailureRing.end()
        return written
    }

    /** [failed] for a runner that did not [begin] the test (testkit's own tests, which drive the recording machinery themselves). */
    fun failedPlain(
        test: TestName,
        failure: Throwable,
    ): EvidenceWritten = TestFlights.bundled(test, failure, FailureRing.text())

    /** The system property a task sets to `off` to keep no ring. */
    const val RING_PROPERTY = "core.flight.ring"
}
