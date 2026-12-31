package app

val o = QuicClientOptions.Default.withReplay(QuicTraceCapture.sharing(sink))
val p = options.withTrace(Tracing.Off)
val q = options.withReplay(capture)
val text = "withTrace(Tracing.Captured(x))"
