package com.ditchoom.http.h2.testkit

import com.ditchoom.sansio.CaptureVerdict
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The recorded h2spec cases read on every platform from the Kotlin holder (no platform here can read the repository's files). */
class H2SpecFixturesTest {
    @Test
    fun everyCaseOfTheServerRunHasAFixtureThatReadsBack() {
        val all = H2SpecFixtures.all
        assertEquals(147, all.size)
        assertEquals(147, all.map { it.id.source }.toSet().size)
        assertEquals(
            mapOf(H2SpecGroup.Generic to 44, H2SpecGroup.Http2 to 95, H2SpecGroup.Hpack to 8),
            all.groupingBy { it.id.group }.eachCount(),
        )
        for (f in all) assertTrue(f.connections.isNotEmpty(), "${f.id.source} has no connection")
    }

    @Test
    fun theToolsOwnVerdictWasRecordedAndItIsTheLedgers() {
        // h2spec failed exactly the two RFC 7540 section 5.3.1 cases: RFC 9113 retired the priority tree and our server follows it.
        val failed = H2SpecFixtures.all.filter { it.verdict == CaptureVerdict.Failed }.map { it.id }
        assertEquals(
            listOf(CaseId.H2Spec(H2SpecGroup.Http2, "5.3.1", 1), CaseId.H2Spec(H2SpecGroup.Http2, "5.3.1", 2)),
            failed,
        )
    }

    @Test
    fun everyFileSaysWhereItsBytesCameFromAndTheNoticeShipsWithThem() {
        for (id in H2SpecFixtures.ids) {
            val p = H2SpecFixtures.provenanceOf(H2SpecFixtures.fileBytes(H2SpecFixtures.fileName(id)))
            assertEquals("h2spec", p.case.suite)
            assertEquals(id.source, p.case.id)
            assertEquals("v2.6.0", p.tool.version)
            assertEquals("70ac2294010887f48b18e2d64f5cccd48421fad1", p.tool.commit)
            assertEquals("MIT", p.licence.spdx)
            assertEquals("META-INF/third-party/http2-testkit/h2spec.md", p.licence.notice)
            assertEquals("h2-frames", p.playsAt)
        }
        assertTrue("Moto Ishizawa" in H2SpecFixtures.NOTICE && "MIT" in H2SpecFixtures.NOTICE)
    }

    @Test
    fun aCaseThatAnswersWithTheHelloAndNothingElseHasNoPhase() {
        val preface = H2SpecFixtures.fixture(CaseId.H2Spec(H2SpecGroup.Generic, "1", 1)).connections.single()
        assertEquals(0, preface.phases.size)
        assertEquals(39, preface.hello().remaining())
        val invalid = H2SpecFixtures.fixture(CaseId.H2Spec(H2SpecGroup.Http2, "3.5", 2)).connections.single()
        assertEquals(0, invalid.phases.size)
        assertEquals(30, invalid.hello().remaining(), "the invalid preface is the whole of what the tool sent")
    }

    @Test
    fun aCaseThatWaitsForTheServerIsInPhasesEachAwaitingTheFirstFrame() {
        // 5.1/11: a GET that ends the request, then (once the server answered it) a DATA frame on the closed stream.
        val c = H2SpecFixtures.fixture(CaseId.H2Spec(H2SpecGroup.Http2, "5.1", 11)).connections.single()
        assertEquals(2, c.phases.size)
        assertEquals(
            HEADERS,
            c.phases[0]
                .awaits
                .first()
                .type,
        )
        assertEquals(
            1,
            c.phases[0]
                .awaits
                .first()
                .stream,
        )
    }

    @Test
    fun aCaseThatNeededAProbeConnectionKeepsBothAndTheCaseIsTheLast() {
        // 6.5.3/1: h2spec first fetched the response to learn its size, then made the connection the case is about.
        val f = H2SpecFixtures.fixture(CaseId.H2Spec(H2SpecGroup.Http2, "6.5.3", 1))
        assertEquals(2, f.connections.size)
        assertEquals(
            1,
            f.connections
                .first()
                .phases.size,
        )
        assertEquals(
            2,
            f.connections
                .last()
                .phases.size,
        )
    }

    private companion object {
        const val HEADERS = 1
    }
}
