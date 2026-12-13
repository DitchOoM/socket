package com.ditchoom.tcp

/** True on ART (a device or emulator: `java.vm.name` is "Dalvik" at every API level); false on a JDK, host unit tests included. */
internal val onAndroidRuntime: Boolean = System.getProperty("java.vm.name") == "Dalvik"
