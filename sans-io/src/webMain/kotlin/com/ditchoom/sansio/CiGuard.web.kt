package com.ditchoom.sansio

// Node has an environment; a browser has none and is never CI.
private fun ciFromProcess(): String = js("(typeof process !== 'undefined' && process.env && process.env.CI) ? String(process.env.CI) : ''")

internal actual fun runsOnCi(): Boolean = ciValueMeansCi(ciFromProcess())
