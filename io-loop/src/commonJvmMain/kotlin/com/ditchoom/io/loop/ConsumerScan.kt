package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.function.Consumer

/** The JDK's `Selector.select(Consumer)` family: allocation-free, absent from Android before API 33.
 * Made only where selectedKeysOfThisRuntime() / jdkStackOfThisRuntime() found it at runtime, so Android lint's NewApi is suppressed.
 */
@Suppress("NewApi")
@InternalIoApi
class ConsumerScan(
    private val selector: Selector,
    private val onReady: Consumer<SelectionKey>,
) {
    fun forever(): Int = selector.select(onReady)

    fun timed(millis: Long): Int = selector.select(onReady, millis)

    fun now(): Int = selector.selectNow(onReady)
}
