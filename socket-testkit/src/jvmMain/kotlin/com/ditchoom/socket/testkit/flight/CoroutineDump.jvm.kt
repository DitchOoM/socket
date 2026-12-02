package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.debug.DebugProbes
import kotlinx.coroutines.debug.State
import java.io.ByteArrayOutputStream
import java.io.PrintStream

private const val PLATFORM = "jvm"
private const val PROBES_CLASS = "kotlinx/coroutines/debug/DebugProbes.class"

/** What this JVM's run does about [DebugProbes], decided once. */
private sealed interface Probes {
    data object On : Probes

    class Off(
        val reason: String,
    ) : Probes
}

/**
 * Installed once per JVM by class initialization, so no thread dumps before the install finishes. Off unless the test
 * task sets `core.coroutines.dump=on`: the allocation and timing gates leave it unset, because the probes allocate per
 * coroutine.
 */
private object Installed {
    val probes: Probes =
        when {
            jvmSetting("core.coroutines.dump", "CORE_COROUTINES_DUMP") != "on" -> Probes.Off("core.coroutines.dump is not on for this task")
            Installed::class.java.classLoader.getResource(PROBES_CLASS) == null ->
                Probes.Off("kotlinx-coroutines-debug is not on the test classpath")
            else -> {
                DebugProbes.install()
                Probes.On
            }
        }
}

internal actual fun installCoroutineProbes() {
    Installed.probes
}

internal actual fun dumpCoroutines(): CoroutineDump =
    when (val probes = Installed.probes) {
        is Probes.Off -> CoroutineDump.Unavailable(PLATFORM, probes.reason)
        is Probes.On ->
            if (DebugProbes.dumpCoroutinesInfo().let { it.size <= 1 && it.all { c -> c.state == State.RUNNING } }) {
                CoroutineDump.Empty
            } else {
                val out = ByteArrayOutputStream()
                PrintStream(out, true, Charsets.UTF_8).use { DebugProbes.dumpCoroutines(it) }
                CoroutineDump.Taken(out.toString(Charsets.UTF_8))
            }
    }

/** A ring when the task sets `core.coroutines.dump=on`, read per body so a test can run one without it. */
internal actual fun startResumeTrail(events: Int): ResumeTrail = trailOf(jvmSetting("core.coroutines.dump", "CORE_COROUTINES_DUMP"), events)

internal actual fun dumpHeap(
    stem: String,
    directory: String,
): HeapDump = HeapDump.NotTaken("heap dumps are taken on Android devices only")

/** `core.flight.stall` / `CORE_FLIGHT_STALL` seconds, under the `core.coroutines.dump` switch. */
internal actual fun stallBound(): StallBound =
    stallBoundOf(jvmSetting("core.coroutines.dump", "CORE_COROUTINES_DUMP"), jvmSetting("core.flight.stall", "CORE_FLIGHT_STALL"))
