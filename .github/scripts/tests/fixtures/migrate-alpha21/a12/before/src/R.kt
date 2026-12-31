package app

val o = QuicClientOptions.Default.withTrace(Tracing.Captured(QuicTraceCapture.sharing(sink)))
val p = options.withTrace(Tracing.Off)
val q = options.withTrace(
    Tracing.Captured(capture),
)
val text = "withTrace(Tracing.Captured(x))"
