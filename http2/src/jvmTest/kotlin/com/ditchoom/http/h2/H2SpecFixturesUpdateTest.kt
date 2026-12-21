package com.ditchoom.http.h2

import java.io.File
import kotlin.test.Test

/**
 * `fixtures update h2spec`: runs the real h2spec once per case and writes the fresh fixture files into the directory
 * `H2SPEC_FIXTURES_UPDATE` names (the kit's `http2-testkit/fixtures/h2spec`), then run `python3 -I scripts/conformance/h2spec_fixtures_holder.py`
 * to regenerate the Kotlin holder. A person does this and commits the diff: no test ever records by itself, and CI never commits.
 * Skipped unless both `H2SPEC_BIN` and `H2SPEC_FIXTURES_UPDATE` are set.
 */
internal class H2SpecFixturesUpdateTest {
    @Test
    fun writeTheFreshFixtures() {
        val bin = System.getenv("H2SPEC_BIN")?.takeIf { it.isNotBlank() } ?: return
        val dir = System.getenv("H2SPEC_FIXTURES_UPDATE")?.takeIf { it.isNotBlank() } ?: return
        val runs = H2SpecCapture(bin).run(H2SpecCapture.pinned)
        for (run in runs) {
            val file = File(dir, H2SpecCapture.fileName(run.id))
            file.parentFile.mkdirs()
            file.writeBytes(ByteArray(run.file.limit()) { run.file[it] })
            run.file.freeNativeMemory()
        }
        println(
            "h2spec fixtures: ${runs.size} cases, connections per case ${runs.groupingBy {
                it.connections
            }.eachCount()}, verdicts ${runs.groupingBy { it.verdict }.eachCount()}",
        )
    }
}
