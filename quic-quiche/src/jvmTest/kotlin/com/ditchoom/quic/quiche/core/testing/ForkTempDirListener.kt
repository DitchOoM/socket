package com.ditchoom.quic.quiche.core.testing

import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestPlan
import java.io.File
import java.nio.file.Files

/**
 * A directory of its own for each test JVM's temp files. The temp directory is machine-wide state: the PEM hand-off tests ask
 * "what did this process leave in it", and beside another test JVM of the same task (`maxParallelForks`) that answer is the
 * other process's files coming and going. Each JVM moves `java.io.tmpdir` under the task's own to `fork-<pid>` before its first test,
 * so what is in the directory is what this process put there; the directory is removed at the end if the process left it empty
 * (a leftover stays, as evidence).
 *
 * The JDK reads the property when it first makes a temp file and keeps it, so the move is proved right away: a file made now must
 * land in the new directory, or the run stops here and not later with a puzzling "the hand-off left a file".
 * Only the task that names the pool-out files (`jvmTest`) moves it: the other tasks run one JVM at a time.
 */
class ForkTempDirListener : TestExecutionListener {
    private var own: File? = null

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        if (System.getProperty("quiche.poolOut.violations") == null) return
        val base = File(System.getProperty("java.io.tmpdir"))
        val dir = File(base, "fork-${ProcessHandle.current().pid()}")
        check(dir.isDirectory || dir.mkdirs()) { "cannot create the fork's temp directory $dir" }
        System.setProperty("java.io.tmpdir", dir.path)
        val probe = Files.createTempFile("fork-probe", ".tmp")
        try {
            check(probe.parent.toFile().canonicalFile == dir.canonicalFile) {
                "the JDK already fixed its temp directory (${probe.parent}) before the fork's own ($dir) could be set"
            }
        } finally {
            Files.deleteIfExists(probe)
        }
        own = dir
    }

    override fun testPlanExecutionFinished(testPlan: TestPlan) {
        own?.delete() // only an empty directory goes
    }
}
