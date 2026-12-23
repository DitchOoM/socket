package com.ditchoom.tcp

/** Whether this run's platform can read the descriptor limit: a JVM through the JDK's bean, Android through /proc, which a Mac host of its unit tests lacks. */
internal expect fun descriptorLimitIsReadable(): Boolean
