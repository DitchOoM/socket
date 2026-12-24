package com.ditchoom.quic.quiche.trace

/**
 * Has [handOn] run, and waited for, before the process ends in the ways a process can still say so: the shutdown of a JVM, an uncaught
 * exception on Android and Kotlin/Native. On iOS it also runs, unwaited for, as the app goes to the background.
 *
 * On Android and Kotlin/Native [set] takes the process's place for an uncaught-exception handler. It calls the one that was there before
 * once [handOn] is over, which delays a crash, on the main thread too, by [LiveTraces.LAST_WAIT] at most, and not at all while nothing
 * records. It stays there: another library may set its own handler at any time, and one that is taken out again could take that along.
 *
 * [set] is called once.
 */
internal expect class ProcessEndHook(
    handOn: suspend () -> Unit,
) {
    fun set()
}
