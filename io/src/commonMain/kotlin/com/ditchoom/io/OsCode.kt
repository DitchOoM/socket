package com.ditchoom.io

import kotlin.jvm.JvmInline

/**
 * An operating-system error number, as the platform numbered it (`errno` on POSIX, the Win32 error on Windows), carried as
 * data and never as text: a failure that no typed case names still says exactly which error the system gave. The numbers
 * differ between platforms (`ENOSPC` is 28 on Linux and Darwin), so read it next to the platform that produced it.
 */
@ExperimentalIoApi
@JvmInline
value class OsCode(
    val number: Int,
) {
    override fun toString(): String = "OsCode($number)"
}
