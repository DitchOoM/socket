package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes

/**
 * The one way into the JDK's `java.lang.foreign`, which backs every native buffer on JDK 21 and newer: `MemorySegment` first.
 *
 * On JDK 21 its classes initialise each other in circles. `MemorySegment` makes a `NativeMemorySegmentImpl`, whose parent needs
 * `MemorySegment`; that one makes a `GlobalSession`, whose parent `MemorySessionImpl` makes a `GlobalSession`. A thread that begins with
 * `Arena.ofShared()` (a pool's first slab) while another begins with `MemorySegment` (a buffer of `BufferFactory.Default`) each hold the
 * class the other needs, and both wait for ever: no deadline, interrupt or close reaches a thread inside a class initialiser. Whoever
 * begins with `MemorySegment` holds the lock of that class first, so a second thread waits outside the circle.
 *
 * [first] runs before the first buffer of an open is made. The JDK 21 tier of a module, which can name the class, reads
 * `MemorySegment.NULL` before anything else of the package (`scripts/FfmFirstUseCheck.java` holds it to that).
 */
@InternalIoApi
object ForeignMemory {
    init {
        // Begins with MemorySegment.ofBuffer on JDK 21 and newer; before it, and on Android, one byte of a buffer that uses none of this.
        BufferFactory.Default.allocate(1.bytes).let { }
    }

    /** Returns once `MemorySegment` and all it initialises are ready, on whichever thread came first. One read of a field after that. */
    fun first() = Unit
}
