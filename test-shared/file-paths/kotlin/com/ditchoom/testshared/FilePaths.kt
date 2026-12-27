package com.ditchoom.testshared

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.getOrElse

/** [text], a path the test wrote itself, as the path it is. */
internal fun pathOf(text: String): FilePath = FilePath.of(text).getOrElse { error("$it") }
