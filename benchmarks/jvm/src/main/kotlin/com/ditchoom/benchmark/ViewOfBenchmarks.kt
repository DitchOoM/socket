@file:OptIn(com.ditchoom.http.InternalHttpApi::class, com.ditchoom.http.ExperimentalHttpApi::class)

package com.ditchoom.benchmark

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.viewOf
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit

/** One header value's view, as every `FieldList.value` of an H1 head takes it: the cost of [viewOf] on a head's bytes. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class ViewOfBenchmarks {
    private lateinit var head: PlatformBuffer

    @Setup
    fun setUp() {
        head = BufferFactory.Default.allocate(4096.bytes)
        head.position(0)
        head.setLimit(1500)
    }

    @TearDown
    fun tearDown() = head.freeNativeMemory()

    @Benchmark
    fun valueView() = viewOf(head, 200, 236)
}
