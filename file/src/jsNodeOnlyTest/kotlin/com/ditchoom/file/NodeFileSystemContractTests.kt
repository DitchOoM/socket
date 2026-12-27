package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.DirectorySyncSupport
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig

private fun newTempDir(): String = js("require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'file-contract-'))") as String

/** The Node engine keeps the contract the in-memory file system keeps, on a real temporary directory. */
class NodeFileSystemContractTests : FileContract() {
    override val directorySync: DirectorySyncSupport
        get() = if (platformName() == "win32") DirectorySyncSupport.Refused else DirectorySyncSupport.Supported

    override suspend fun rig(): FileRig = FileRig(FileSystem.System, FilePath.of(newTempDir()).fold({ it }, { error("$it") }))
}
