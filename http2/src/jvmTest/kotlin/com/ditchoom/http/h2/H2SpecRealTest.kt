package com.ditchoom.http.h2

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.Disposition
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import java.io.File
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The real h2spec (summerwind/h2spec v2.6.0) against [H2TestServer] over h2c with prior knowledge, once plain and once `--strict`.
 * Skipped unless `H2SPEC_BIN` names the binary, so a machine without it passes without running it. The run is held to the ledger
 * [H2SpecServedLedgerTest]: every case h2spec prints must pass, except the cases the ledger records as `Deviates`, which must fail
 * (a deviation that starts passing is a stale ledger row). A case h2spec prints that the ledger does not pin, or a pinned case
 * h2spec no longer prints, fails the run.
 *
 * Fetch (the same release the CI step pins; the checksum is of the tarball):
 * ```
 * linux amd64   https://github.com/summerwind/h2spec/releases/download/v2.6.0/h2spec_linux_amd64.tar.gz
 *               sha256 157ee0de702e01ad40e752dbf074b366027e550c8e7504f9450da2809e279318
 * darwin amd64  https://github.com/summerwind/h2spec/releases/download/v2.6.0/h2spec_darwin_amd64.tar.gz
 *               sha256 981cb9f90a6f5e36300063022bd4eb7438d3dcf66d63a146a8541359697d1601
 * tag v2.6.0 = commit 70ac2294010887f48b18e2d64f5cccd48421fad1
 * ```
 * Unpack into a new empty directory and run `H2SPEC_BIN=<dir>/h2spec ./gradlew :http2:jvmTest --tests '*H2SpecRealTest'`. There is no
 * arm64 build, and a Mac without Rosetta cannot run the darwin one: run the linux binary on a Linux box against a forwarded port.
 */
internal class H2SpecRealTest {
    private class Result(
        val group: H2SpecGroup,
        val section: String,
        val description: String,
        val passed: Boolean,
    )

    @Test
    fun h2specRunsAsTheLedgerSays() {
        val bin = System.getenv("H2SPEC_BIN")?.takeIf { it.isNotBlank() } ?: return
        for (strict in listOf(false, true)) check(bin, strict)
    }

    /**
     * The drift check: the committed fixtures (`:http2-testkit`) are what the pinned h2spec sends now. Runs the tool once per case,
     * as the update does, and fails with "fixture stale" naming the cases that differ; `H2SPEC_FRESH_DIR` receives the fresh capture
     * for the workflow to upload.
     */
    @Test
    fun fixturesAreWhatH2specSendsNow() {
        val bin = System.getenv("H2SPEC_BIN")?.takeIf { it.isNotBlank() } ?: return
        val freshDir = System.getenv("H2SPEC_FRESH_DIR")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val runs = H2SpecCapture(bin).run(H2SpecCapture.pinned)
        try {
            H2SpecDrift.check(runs, freshDir)
        } finally {
            for (run in runs) run.file.freeNativeMemory()
        }
    }

    private fun check(
        bin: String,
        strict: Boolean,
    ) {
        val label = if (strict) "--strict" else "plain"
        val report = File.createTempFile("h2spec", ".xml")
        val log = File.createTempFile("h2spec", ".log")
        try {
            val results =
                H2TestServer().use { server ->
                    val command = mutableListOf(bin, "-h", "127.0.0.1", "-p", server.port.toString(), "-o", "5", "-j", report.path)
                    if (strict) command += "--strict"
                    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
                    assertTrue(process.waitFor(5, TimeUnit.MINUTES), "h2spec $label did not finish")
                    parse(report)
                }
            val deviating = deviating()
            val failures = mutableListOf<String>()
            val seen = HashSet<Pair<CaseId.H2Spec, String>>()
            for (r in results) {
                val id = pinned[Triple(r.group, r.section, r.description)]
                if (id == null) {
                    failures += "h2spec printed a case the ledger does not pin: ${r.group}/${r.section} ${r.description}"
                    continue
                }
                seen += id to r.description
                val mustDeviate = id in deviating
                if (r.passed == mustDeviate) {
                    failures +=
                        if (mustDeviate) {
                            "${id.source} is a ledgered Deviates but h2spec passed it: the ledger row is stale"
                        } else {
                            "${id.source} (${r.description}) failed h2spec"
                        }
                }
            }
            if (strict) {
                val missing = pinned.values.filter { id -> seen.none { it.first == id } }
                for (id in missing) failures += "${id.source} is pinned but h2spec did not print it"
            }
            assertTrue(failures.isEmpty(), "h2spec $label (log ${log.path}):\n" + failures.joinToString("\n"))
            assertEquals(deviating.size, results.count { !it.passed }, "h2spec $label: failures other than the ledgered deviations")
        } finally {
            report.delete()
            log.delete()
        }
    }

    private fun deviating(): Set<CaseId> =
        H2SpecServedLedgerTest()
            .ledger.entries
            .filter { it.value is Disposition.Deviates }
            .keys
            .toSet()

    private fun parse(report: File): List<Result> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report)
        val cases = doc.getElementsByTagName("testcase")
        val out = ArrayList<Result>()
        for (i in 0 until cases.length) {
            val node = cases.item(i) as org.w3c.dom.Element
            val (group, section) = node.getAttribute("package").split("/", limit = 2)
            val failed = node.getElementsByTagName("error").length + node.getElementsByTagName("failure").length > 0
            out +=
                Result(
                    group = H2SpecGroup.valueOf(group.replaceFirstChar { it.uppercase() }),
                    section = section,
                    // h2spec escapes its report twice; the ledger spells quotes with '
                    description = node.getAttribute("classname").replace("&quot;", "'").replace("\"", "'"),
                    passed = !failed,
                )
        }
        return out
    }

    private companion object {
        val pinned: Map<Triple<H2SpecGroup, String, String>, CaseId.H2Spec> =
            (h2specGenericCases + h2specHttp2Cases + h2specHpackCases).entries.associate { (id, text) ->
                Triple(id.group, id.section, text.replace("\"", "'")) to id
            }
    }
}
