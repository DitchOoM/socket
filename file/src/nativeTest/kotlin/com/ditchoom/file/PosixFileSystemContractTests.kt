@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.mkdtemp

/** A fresh directory on the real disk, which the test owns. */
internal fun newTempDir(): String =
    memScoped {
        val base = (getenv("TMPDIR")?.toKString() ?: "/tmp").trimEnd('/')
        val template = "$base/file-contract-XXXXXX".cstr.getPointer(this)
        mkdtemp(template)?.toKString() ?: error("no temporary directory under $base")
    }

/** The platform engine keeps the contract the in-memory file system keeps, on a real temporary directory. */
class PosixFileSystemContractTests : FileContract() {
    override suspend fun rig(): FileRig = FileRig(FileSystem.System, FilePath.of(newTempDir()).fold({ it }, { error("$it") }))
}
