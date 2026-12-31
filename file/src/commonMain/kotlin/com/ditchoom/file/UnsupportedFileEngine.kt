package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/** The engine of a platform with no file system (a browser): every call answers [FileFailure.Unsupported]. */
@ExperimentalIoApi
internal object UnsupportedFileEngine : FileEngine {
    private fun <T> no(): Outcome<T, Failure> = Outcome.failed(FileFailure.Unsupported(FileFeature.FileSystem))

    override suspend fun openRead(path: FilePath): Outcome<ReadScope, Failure> = no()

    override suspend fun openWrite(
        path: FilePath,
        create: Create,
    ): Outcome<WriteScope, Failure> = no()

    override suspend fun openReplacement(
        path: FilePath,
        of: FilePath,
    ): Outcome<WriteScope, Failure> = no()

    override suspend fun openAppend(
        path: FilePath,
        create: Create,
    ): Outcome<AppendScope, Failure> = no()

    override suspend fun metadata(path: FilePath): Outcome<FileMetadata, Failure> = no()

    override suspend fun createDirectories(path: FilePath): Outcome<Unit, Failure> = no()

    override suspend fun delete(
        path: FilePath,
        missing: Missing,
    ): Outcome<Unit, Failure> = no()

    override suspend fun move(
        from: FilePath,
        to: FilePath,
    ): Outcome<Unit, Failure> = no()

    override suspend fun listEach(
        dir: FilePath,
        block: (FilePath, FileKind) -> Unit,
    ): Outcome<Unit, Failure> = no()

    override suspend fun syncDirectory(
        dir: FilePath,
        durability: Durability,
    ): Outcome<Durability, Failure> = no()

    override suspend fun lock(path: FilePath): Outcome<FileLock, Failure> = no()

    override fun withBufferFactory(factory: BufferFactory): FileEngine = this
}
