package com.ditchoom.testkit.flight

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.getOrElse

/** [text], which this kit put together itself, as the path it is. */
internal fun filePathOf(text: String): FilePath = FilePath.of(text).getOrElse { throw AssertionError(it.toString()) }
