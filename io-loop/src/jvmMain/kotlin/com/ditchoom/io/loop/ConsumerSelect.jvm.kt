package com.ditchoom.io.loop

/** Every JDK we run on (17 and later) has `Selector.select(Consumer)`; it came with Java 11. */
internal actual fun hasConsumerSelect(): Boolean = true
