@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.DT_REG
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.mkdtemp
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.rmdir
import platform.posix.unlink

/** POSIX file access for native test members that inspect what a connection left on disk. */
internal object NativeTestFiles {
    /** A new, empty directory under `TMPDIR` (or `/tmp`), as an absolute path. */
    fun newDirectory(prefix: String): String =
        memScoped {
            val base = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"
            val template = "$base/$prefix-XXXXXX".cstr.getPointer(this)
            mkdtemp(template)?.toKString() ?: throw AssertionError("mkdtemp failed under $base")
        }

    /** Every regular file directly in [dir], by name, with its text. */
    fun filesIn(dir: String): Map<String, String> = namesIn(dir).associateWith { readText("$dir/$it") }

    /** The regular files' names in [dir], without opening any: other processes' files may come and go meanwhile. */
    fun namesIn(dir: String): List<String> {
        val stream = opendir(dir) ?: throw AssertionError("cannot open directory $dir")
        val names = mutableListOf<String>()
        try {
            while (true) {
                val entry = readdir(stream)?.pointed ?: break
                if (entry.d_type.toInt() == DT_REG) names += entry.d_name.toKString()
            }
        } finally {
            closedir(stream)
        }
        return names
    }

    /** Removes [dir] and the regular files directly in it. */
    fun removeDirectory(dir: String) {
        for (name in namesIn(dir)) unlink("$dir/$name").let { }
        rmdir(dir).let { }
    }

    /** Writes [text] to the file at [path], replacing what was there. */
    fun writeText(
        path: String,
        text: String,
    ) {
        val bytes = text.encodeToByteArray()
        val file = fopen(path, "w") ?: throw AssertionError("cannot create $path")
        try {
            val written =
                bytes.usePinned { pinned ->
                    if (bytes.isEmpty()) 0 else fwrite(pinned.addressOf(0), 1.convert(), bytes.size.convert(), file).toInt()
                }
            if (written != bytes.size) throw AssertionError("wrote $written of ${bytes.size} bytes to $path")
        } finally {
            fclose(file)
        }
    }

    /** The text of the file at [path]. */
    fun readText(path: String): String = readBytes(path).decodeToString()

    fun readBytes(path: String): ByteArray =
        memScoped {
            val file = fopen(path, "rb") ?: throw AssertionError("cannot open $path")
            try {
                val chunkSize = 65536
                val chunk = allocArray<ByteVar>(chunkSize)
                var bytes = ByteArray(0)
                while (true) {
                    val n = fread(chunk, 1.convert(), chunkSize.convert(), file).toInt()
                    if (n <= 0) break
                    bytes += chunk.readBytes(n)
                }
                bytes
            } finally {
                fclose(file)
            }
        }
}
