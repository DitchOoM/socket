package com.ditchoom.transport

import org.jetbrains.lincheck.strategy.managed.SnapshotTracker
import java.lang.management.ManagementFactory
import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Why the model checks run on the serial collector (`lincheckCollector` in the root build), and that they do. */
class LincheckCollectorLincheckTest {
    /**
     * Lincheck writes the private fields of a reference its snapshot reached: here `referent`, which a program can see, and `discovered`, which
     * is the collector's, the same way. When this is red, Lincheck leaves references alone and the model checks may run on any collector.
     */
    @Test
    fun aSnapshotWritesAReferencesPrivateFieldsBack() {
        val referent = Any()
        val reference = PhantomReference(referent, ReferenceQueue<Any>())
        val reached = arrayListOf<Any>(reference)
        val snapshot = SnapshotTracker()
        snapshot.trackObjectAsRoot(reached)
        snapshot.trackObjects(arrayOf(reached))
        reference.clear()
        assertFalse(reference.refersTo(referent))
        snapshot.restoreValues()
        assertTrue(reference.refersTo(referent), "a reference is no longer written back")
    }

    /** The serial collector's two halves. Any other finds references while the program runs, or may one day. */
    @Test
    fun theModelChecksRunOnTheSerialCollector() =
        assertEquals(setOf("Copy", "MarkSweepCompact"), ManagementFactory.getGarbageCollectorMXBeans().mapTo(HashSet()) { it.name })
}
