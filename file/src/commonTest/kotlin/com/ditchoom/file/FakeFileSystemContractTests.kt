package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig

/** The in-memory file system keeps the contract every engine keeps. */
class FakeFileSystemContractTests : FileContract() {
    override suspend fun rig(): FileRig =
        FileRig(FakeFileSystem().system, FilePath.of("/scratch").fold({ it }, { error("$it") })).also {
            it.fs.createDirectories(it.dir).fold({ }, { why -> error("$why") })
        }
}
