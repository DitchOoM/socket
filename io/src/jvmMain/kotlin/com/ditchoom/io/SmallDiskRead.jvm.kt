package com.ditchoom.io

internal actual inline fun <T> withSmallDiskReadPermitted(block: () -> T): T = block()
