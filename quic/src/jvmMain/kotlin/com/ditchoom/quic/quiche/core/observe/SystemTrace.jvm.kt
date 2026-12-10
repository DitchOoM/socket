package com.ditchoom.quic.quiche.core.observe

internal actual fun traceBegin(section: TraceSection): TraceMark = TraceMark.Skipped

internal actual fun traceEnd(mark: TraceMark) = Unit
