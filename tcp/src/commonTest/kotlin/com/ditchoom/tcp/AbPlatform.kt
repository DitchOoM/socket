package com.ditchoom.tcp

/** The environment variable [name] of the test process, or null: how an opt-in measurement is switched on and tuned. */
internal expect fun abEnv(name: String): String?

/** The CPU time this process has used, in nanoseconds, or -1 where the platform cannot say. */
internal expect fun abProcessCpuNanos(): Long
