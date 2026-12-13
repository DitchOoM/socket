package com.ditchoom.udp

/** True on ART (a device or emulator), where `java.vm.name` is "Dalvik" whatever the API level; false on a JDK, host unit tests included. */
internal val onAndroidRuntime: Boolean = System.getProperty("java.vm.name") == "Dalvik"
