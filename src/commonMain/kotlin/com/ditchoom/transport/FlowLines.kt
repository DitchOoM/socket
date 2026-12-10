package com.ditchoom.transport

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Regroups arbitrarily chunked text into lines, dropping the `\n` or `\r\n` that ends each. */
internal fun Flow<String>.lines(): Flow<String> =
    flow {
        var remainder = ""
        collect { chunk ->
            val combined = if (remainder.isEmpty()) chunk else remainder + chunk
            var start = 0
            while (true) {
                val idx = combined.indexOf('\n', start)
                if (idx == -1) break
                val lineEnd = if (idx > start && combined[idx - 1] == '\r') idx - 1 else idx
                emit(combined.substring(start, lineEnd))
                start = idx + 1
            }
            remainder = if (start > 0) combined.substring(start) else combined
        }
        if (remainder.isNotEmpty()) {
            emit(if (remainder.endsWith('\r')) remainder.dropLast(1) else remainder)
        }
    }
