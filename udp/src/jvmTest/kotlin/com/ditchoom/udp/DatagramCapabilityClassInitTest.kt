package com.ditchoom.udp

import com.ditchoom.transport.datagram.DatagramCapability
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import javax.management.ObjectName
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A thread that reads one [DatagramCapability] and one that makes an endpoint's capabilities begin at the two ends of that family of classes.
 * Were the list of all keys in the parent's initialiser, each would hold the class the other waits for, for ever.
 *
 * The order is forced: in a class loader of their own the classes are fresh, and the thread that makes the capabilities is held where it asks
 * for a key's class, if it holds the parent then, until the other thread waits for the parent (or is through). `checkClassInit` keeps every
 * other family of the published classes out of this.
 */
class DatagramCapabilityClassInitTest {
    @Test
    fun aKeyAndTheCapabilitiesAreReadyWhicheverThreadComesFirst() {
        val key = CompletableFuture<Unit>()
        lateinit var reader: Thread
        val fresh =
            FreshClasses { asked ->
                if (asked == ANOTHER_KEY && Thread.currentThread().name == MAKER && !key.isDone) {
                    reader.start()
                    while (!key.isDone && !waitsForTheParent()) Thread.onSpinWait()
                }
            }
        // Loaded before, so that its load is not what the reader waits for.
        Class.forName(KEY, false, fresh).let { }
        reader = initialising(READER, KEY, fresh, key)
        val made = CompletableFuture<Unit>()
        initialising(MAKER, CAPABILITIES, fresh, made).start()

        while (!(made.isDone && key.isDone)) {
            val dump = threads()
            val maker = dump.waitsFor(MAKER)
            assertEquals("", if (maker == KEY && dump.waitsFor(READER) == PARENT) "$MAKER waits for $KEY, $READER for $PARENT" else "")
            if (made.isDone && reader.state == Thread.State.NEW) reader.start()
        }
        made.get()
        key.get()
    }

    private fun initialising(
        name: String,
        type: String,
        from: ClassLoader,
        done: CompletableFuture<Unit>,
    ) = Thread({
        runCatching { Class.forName(type, true, from) }.fold({ done.complete(Unit) }, { done.completeExceptionally(it) }).let { }
    }, name).apply { isDaemon = true }

    private fun waitsForTheParent() = threads().waitsFor(READER) == PARENT

    /** The class whose initialiser the thread [name] waits for, or an empty text. */
    private fun String.waitsFor(name: String): String =
        split("\n\n")
            .firstOrNull { it.startsWith("\"$name\"") }
            ?.substringAfter("waiting on the Class initialization monitor for ", "")
            ?.substringBefore('\n')
            ?.trim()
            .orEmpty()

    private fun threads(): String =
        ManagementFactory.getPlatformMBeanServer().invoke(
            ObjectName("com.sun.management:type=DiagnosticCommand"),
            "threadPrint",
            arrayOf<Any>(emptyArray<String>()),
            arrayOf(Array<String>::class.java.name),
        ) as String

    /** Defines this module's classes itself, so that each is initialised anew; [asks] runs before it defines one. */
    private class FreshClasses(
        private val asks: (String) -> Unit,
    ) : ClassLoader(DatagramCapability::class.java.classLoader) {
        override fun loadClass(
            name: String,
            resolve: Boolean,
        ): Class<*> {
            if (!name.startsWith("com.ditchoom.udp.")) return super.loadClass(name, resolve)
            return synchronized(getClassLoadingLock(name)) {
                findLoadedClass(name) ?: run {
                    asks(name)
                    val bytes = parent.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
                    findLoadedClass(name) ?: defineClass(name, bytes, 0, bytes.size)
                }
            }
        }

        companion object {
            init {
                registerAsParallelCapable().let { }
            }
        }
    }

    private companion object {
        const val MAKER = "makes-the-capabilities"
        const val READER = "reads-a-key"
        const val PARENT = "com.ditchoom.transport.datagram.DatagramCapability"
        const val KEY = "com.ditchoom.transport.datagram.DatagramCapability\$Multicast"
        const val ANOTHER_KEY = "com.ditchoom.transport.datagram.DatagramCapability\$EcnReceive"
        const val CAPABILITIES = "com.ditchoom.transport.datagram.DatagramCapabilities"
    }
}
