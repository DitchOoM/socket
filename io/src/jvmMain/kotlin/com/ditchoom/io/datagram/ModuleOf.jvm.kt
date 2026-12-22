package com.ditchoom.io.datagram

internal actual fun moduleOf(type: Class<*>): String = type.module.takeIf { it.isNamed }?.name ?: "ALL-UNNAMED"
