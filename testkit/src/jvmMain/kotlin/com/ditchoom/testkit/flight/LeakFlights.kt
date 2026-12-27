package com.ditchoom.testkit.flight

import com.ditchoom.trace.ParkedFlights
import java.io.File

/**
 * Keeps the flight recordings of the one test that passed last until the leak kit has given its verdict on it. The kit settles a
 * test's memory after the test body ended (up to a minute later), so by the time it names a connection the recordings of a
 * passing test are gone. Here the files of a passed test stay on disk, only their names in memory, until the next test begins;
 * a test the kit then names as a LEAK or HELD has its recordings copied to `<into>/flights/<Class>.<method>/` beside the kit's
 * report, together with the findings, and every other test's are deleted. The kit's finding names a memory entry, not a
 * connection, so all of the named test's connections are kept: a test has few, and at most [MAX_TESTS] tests are copied.
 *
 * The runner calls [passed] and the kit's verdict calls [named] on the same thread in either order; each is handled whichever
 * arrives first.
 */
class LeakFlights(
    private val into: File,
) {
    private class Held(
        val test: TestName,
        val parked: ParkedFlights,
    )

    private class Named(
        val test: TestName,
        val findings: MutableList<String> = ArrayList(),
    )

    private var held: Held? = null
    private var named: Named? = null
    private var copied = 0
    private val copiedTests = HashSet<String>()

    /** A test starts: what the previous one kept is dropped. */
    @Synchronized
    fun begin() {
        held?.parked?.drop()
        held = null
        named = null
    }

    /** [test] passed; its recordings are kept in [parked] until the next test begins, or copied if the kit named it. */
    @Synchronized
    fun passed(
        test: TestName,
        parked: ParkedFlights,
    ) {
        held = Held(test, parked)
        if (named?.test?.let { it.testClass == test.testClass && it.method == test.method } == true) copyHeld()
    }

    /** The leak kit named [test] with [finding] (a LEAK or HELD line). */
    @Synchronized
    fun named(
        test: TestName,
        finding: String,
    ) {
        val seen = named?.takeIf { it.test.testClass == test.testClass && it.test.method == test.method } ?: Named(test)
        seen.findings += finding
        named = seen
        if (held?.test?.let { it.testClass == test.testClass && it.method == test.method } == true) {
            copyHeld()
        } else if (key(test) in copiedTests) {
            writeFindings(test, seen.findings)
        }
    }

    /** The test run is over: what is still kept is dropped. */
    fun end() = begin()

    private fun key(test: TestName) = "${test.testClass}.${test.method}"

    private fun copyHeld() {
        val now = held ?: return
        val findings = named?.findings.orEmpty()
        if (copied < MAX_TESTS) {
            val target = File(into, "flights/${key(now.test)}")
            target.mkdirs()
            for (file in now.parked.files) {
                File(
                    file.path.text,
                ).takeIf { it.exists() }?.copyTo(File(target, "${file.label}.trace"), overwrite = true)
            }
            copied++
            copiedTests += key(now.test)
            writeFindings(now.test, findings)
        }
        now.parked.drop()
        held = null
    }

    private fun writeFindings(
        test: TestName,
        findings: List<String>,
    ) {
        val target = File(into, "flights/${key(test)}")
        target.mkdirs()
        File(target, "leak.txt").writeText(findings.joinToString("\n\n") + "\n")
    }

    private companion object {
        const val MAX_TESTS = 20
    }
}
