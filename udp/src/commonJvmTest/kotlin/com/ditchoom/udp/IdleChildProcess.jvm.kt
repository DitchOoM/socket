package com.ditchoom.udp

internal actual fun startIdleChild(): IdleChild? =
    try {
        val process = ProcessBuilder("sleep", "600").redirectErrorStream(true).start()
        IdleChild { process.destroyForcibly().waitFor() }
    } catch (e: java.io.IOException) {
        println("no program to start here: $e") // Windows has no sleep; the caller records the skip
        null
    }
