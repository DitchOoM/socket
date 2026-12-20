package com.ditchoom.io.testkit.contract

import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End

/** Everything a read loop took as UTF-8 text, and the [End] it came to. */
internal class ReadToEnd(
    val text: String,
    val end: End,
)

internal suspend fun ReceiveStream.readToEnd(): ReadToEnd {
    val all = StringBuilder()
    val end = readEach { all.append(readString()) }
    return ReadToEnd(all.toString(), end)
}
