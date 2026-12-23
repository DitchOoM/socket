package com.ditchoom.quic.quiche.core.testing

import java.nio.file.Files

/**
 * The certificate and key files of this process's PEM hand-off that are there now. They are looked for where the JVM puts a temp file,
 * which is asked by making one: a JVM keeps the directory it was started with, whatever `java.io.tmpdir` says later.
 */
internal object KeyFiles {
    fun now(): Set<String> {
        val probe = Files.createTempFile("where-temp-files-go", ".tmp")
        Files.delete(probe)
        return probe.parent
            .toFile()
            .list { _, name -> name.startsWith("ditchoom-peer-") }
            .orEmpty()
            .toSet()
    }
}
