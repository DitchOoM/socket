@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.file.path.FilePath
import com.ditchoom.quic.read
import com.ditchoom.quic.trace.QlogBudget
import com.ditchoom.quic.trace.QlogDirectory
import com.ditchoom.quic.trace.QlogTarget
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds

/**
 * The `QUIC_QLOG_DIR` door's directories: one [QlogDirectory] per path for the life of the process,
 * so every connection written into a directory shares its budget, and the qlog an earlier process left
 * there counts against it too.
 *
 * The budget is [QlogBudget.forWalk] for the walk the directory's server serves — `QUIC_QLOG_WALK_MINUTES`,
 * `QUIC_QLOG_WALK_ECHO_MS` and `QUIC_QLOG_WALK_LANES`, the concurrent connections of every walking
 * device together (JVM: `quic.qlog.walk.minutes`, `quic.qlog.walk.echo.ms`, `quic.qlog.walk.lanes`),
 * each defaulting to the device rig's own walk: two phones, one lane per address family each.
 * Every line the directory reports goes to stdout and to [NOTES] inside the directory, so a pull of the
 * qlog carries its own record of what was dropped and under which budget.
 */
internal object QlogEnvironment {
    const val NOTES = "qlog-budget.log"

    private val directories = AtomicReference<Map<FilePath, QlogDirectory>>(emptyMap())

    /** The budgeted target for the connection named [name] in the qlog directory [path]. */
    fun target(
        path: FilePath,
        name: String,
        wall: kotlin.time.Clock,
    ): QlogTarget = QlogTarget.Budgeted(directory(path, wall), name)

    /** The directory at [path]; its notes are stamped on [wall] of the connection that opened it. */
    fun directory(
        path: FilePath,
        wall: kotlin.time.Clock,
    ): QlogDirectory {
        while (true) {
            val current = directories.load()
            val known = current[path]
            if (known != null) return known
            val settings = WalkSettings.read()
            val created = QlogDirectory(path, settings.budget) { event -> note(path, event.line, wall) }
            if (directories.compareAndSet(current, current + (path to created))) {
                note(path, settings.budget.line, wall)
                settings.ignored.forEach { note(path, it, wall) }
                created.adopt(listQlogFiles(path))
                return created
            }
        }
    }

    /** One line to stdout and to the directory's [NOTES]. */
    fun note(
        path: FilePath,
        line: String,
        wall: kotlin.time.Clock,
    ) {
        println("[qlog] $line")
        appendNote(path, line, wall)
    }

    /** One line to the directory's [NOTES] only, stamped with the wall clock. */
    fun appendNote(
        path: FilePath,
        line: String,
        wall: kotlin.time.Clock,
    ) {
        path.resolve(NOTES).fold({ appendQlogNote(it, "${wall.now()} $line") }, { })
    }

    /** The walk a directory's budget is derived for, and every setting that could not be read as one. */
    private class WalkSettings(
        val budget: QlogBudget,
        val ignored: List<String>,
    ) {
        companion object {
            const val DEFAULT_MINUTES = 4500
            const val DEFAULT_ECHO_MS = 250
            const val DEFAULT_LANES = 4

            fun read(): WalkSettings {
                val ignored = mutableListOf<String>()

                fun number(
                    property: String,
                    variable: String,
                    default: Int,
                ): Int {
                    val setting = environmentSetting(property, variable)
                    if (setting !is EnvironmentSetting.Value) return default
                    val parsed = setting.text.toIntOrNull()
                    if (parsed != null && parsed > 0) return parsed
                    ignored += "QLOG-SETTING-IGNORED $variable=${setting.text} — not a positive whole number; using $default"
                    return default
                }
                val minutes = number("quic.qlog.walk.minutes", "QUIC_QLOG_WALK_MINUTES", DEFAULT_MINUTES)
                val echoMs = number("quic.qlog.walk.echo.ms", "QUIC_QLOG_WALK_ECHO_MS", DEFAULT_ECHO_MS)
                val lanes = number("quic.qlog.walk.lanes", "QUIC_QLOG_WALK_LANES", DEFAULT_LANES)
                return WalkSettings(QlogBudget.forWalk(minutes, echoMs.milliseconds, lanes), ignored)
            }
        }
    }
}
