package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.io.testkit.DirectorySyncSupport
import com.ditchoom.io.testkit.FileContract
import com.ditchoom.io.testkit.FileRig
import java.io.File
import java.nio.file.Files

/** The platform engine keeps the contract the in-memory file system keeps, on a real temporary directory. */
class JvmFileSystemContractTests : FileContract() {
    override val directorySync: DirectorySyncSupport
        get() = if (File.separatorChar == '\\') DirectorySyncSupport.Refused else DirectorySyncSupport.Supported

    override suspend fun rig(): FileRig {
        val dir = Files.createTempDirectory("file-contract")
        Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
        return FileRig(FileSystem.System, FilePath.of(dir.toString()).fold({ it }, { error("$it") }))
    }
}
