package com.ditchoom.http.okhttp

/** The JVM has no such policy. */
internal val platformCleartext: CleartextPolicy = CleartextPolicy { true }

/** The JVM has no main thread that may not wait. */
internal val platformMainThread: MainThreadGuard = MainThreadGuard { }
