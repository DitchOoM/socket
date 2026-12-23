package com.ditchoom.file

import com.ditchoom.outcome.Outcome
import java.nio.channels.FileChannel
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

internal actual fun openFile(
    path: FilePath,
    access: Access,
): Outcome<OpenFile> =
    Outcome.ok(
        OpenFile(
            when (access) {
                Access.Read -> FileChannel.open(Paths.get(path.text), StandardOpenOption.READ)
                is Access.ReadWrite ->
                    FileChannel.open(Paths.get(path.text), StandardOpenOption.READ, StandardOpenOption.WRITE, *access.create.options())
            },
        ),
    )
