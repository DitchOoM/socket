package com.ditchoom.io.datagram

/** Android has no named modules (`Class.getModule` is not in our minimum API). */
internal actual fun moduleOf(type: Class<*>): String = "ALL-UNNAMED"
