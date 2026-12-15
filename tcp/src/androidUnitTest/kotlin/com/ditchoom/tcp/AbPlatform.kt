package com.ditchoom.tcp

internal actual fun abEnv(name: String): String? = System.getenv(name)

internal actual fun abProcessCpuNanos(): Long = -1L
