@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.fgets
import platform.posix.pclose
import platform.posix.popen

/**
 * The `node` the test TLS servers run as child processes. A shell spawned inside an iOS simulator has the minimal PATH
 * of `launchd_sim`, which holds no `node`, but the simulator shares the host's filesystem: a Homebrew install is
 * reachable by its absolute path. So each candidate is asked `--version`, in order, once per process, and the first to
 * answer is the one the launchers use; when none does, [tried] says what each answered and the tests skip loudly.
 */
internal object NodeExecutable {
    private val candidates = listOf("node", "/opt/homebrew/bin/node", "/usr/local/bin/node")
    private val answers: List<Pair<String, String?>> by lazy { candidates.map { it to versionOf(it) } }

    /** The command to start Node with, or null when no candidate runs. */
    val found: String? by lazy { answers.firstOrNull { it.second != null }?.first }

    /** What each candidate answered, for the skip reason. */
    val tried: String get() = answers.joinToString("; ") { "`${it.first} --version` failed" }

    /** The command to start Node with, or an error that says what was tried. */
    fun required(): String = found ?: error("node did not start (tried: $tried)")

    private fun versionOf(command: String): String? {
        val child = popen("'$command' --version 2>&1", "r") ?: return null
        val line =
            memScoped {
                val chars = allocArray<ByteVar>(LINE)
                fgets(chars, LINE, child)?.toKString()
            }
        val status = pclose(child)
        return if (status == 0 && line?.startsWith("v") == true) line.trim() else null
    }

    private const val LINE = 128
}
