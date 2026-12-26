@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.core.testing.platformMigrationSimEnv
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv

/** [NamedAnchorsTestSuite] on Kotlin/Native, whose tests run one after another: each sets the process's environment and puts it back. */
abstract class NativeNamedAnchorsTestSuite : NamedAnchorsTestSuite() {
    private val folder = NativeTestFiles.newDirectory("named-anchors")

    override val env = platformMigrationSimEnv()

    override fun fileWith(
        name: String,
        text: String,
    ): String = "$folder/$name".also { NativeTestFiles.writeText(it, text) }

    override fun whileTheDefaultFileVouchesForTheOther(block: () -> Unit) = withEnvironment(mapOf("SSL_CERT_FILE" to other.chain), block)
}

/** Runs [block] with exactly [set] of the variables that name CA certificates, then puts both back. */
internal fun withEnvironment(
    set: Map<String, String>,
    block: () -> Unit,
) {
    val names = listOf("SSL_CERT_FILE", "SSL_CERT_DIR")
    val before = names.associateWith { getenv(it)?.toKString() }

    fun put(values: Map<String, String?>) =
        names.forEach { name ->
            val value = values[name]
            if (value == null) unsetenv(name) else check(setenv(name, value, 1) == 0)
        }
    put(set)
    try {
        block()
    } finally {
        put(before)
    }
}
