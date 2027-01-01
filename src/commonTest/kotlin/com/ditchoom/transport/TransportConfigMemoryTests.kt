package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The memory an app gives its connections is used on several threads, so a pool made for one is refused where it is given. */
class TransportConfigMemoryTests {
    @Test
    fun aPoolForOneThreadIsRefusedAndTheMessageSaysWhatToMake() {
        val refused =
            assertFailsWith<IllegalArgumentException> {
                TransportConfig.Default.withBufferFactory(BufferPool(factory = BufferFactory.deterministic()))
            }
        assertTrue("ThreadingMode.MultiThreaded" in refused.message.orEmpty(), "${refused.message}")
    }

    @Test
    fun aPoolForManyThreadsAndEveryPlainFactoryAreTakenAsTheyAre() {
        for (factory in listOf(
            BufferPool(ThreadingMode.MultiThreaded),
            BufferFactory.deterministic(),
            BufferFactory.managed(),
            BufferPool.io,
        )) {
            assertSame(factory, TransportConfig.Default.withBufferFactory(factory).bufferFactory)
        }
    }
}
