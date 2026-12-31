package com.ditchoom.file

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import java.nio.channels.FileChannel
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

internal actual fun openFile(
    path: FilePath,
    opening: Opening,
    lane: FileLane,
): Outcome<OpenFile, Failure> =
    Outcome.ok(
        OpenFile(
            when (opening) {
                Opening.Read -> FileChannel.open(Paths.get(path.text), StandardOpenOption.READ)
                is Opening.ReadWrite ->
                    FileChannel.open(Paths.get(path.text), StandardOpenOption.READ, StandardOpenOption.WRITE, *opening.create.options())
            },
        ),
    )
