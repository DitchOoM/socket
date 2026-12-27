package com.ditchoom.io

internal actual fun isMachineError(thrown: Throwable): Boolean = thrown is VirtualMachineError
