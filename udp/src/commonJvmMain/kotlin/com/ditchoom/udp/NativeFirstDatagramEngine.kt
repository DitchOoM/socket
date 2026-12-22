@file:OptIn(
    InternalIoApi::class,
    InternalSocketApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
    InternalQnetApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.EngineFellBack
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.natives.InternalQnetApi
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The engine a JVM or Android app opens its links with: [QnetDatagramEngine] where the host has `libditchoom_qnet` (macOS, Linux,
 * Android: one datagram batch per system call, watched by qnet's own poller), the JDK engine where it does not (Windows, or a classpath
 * without the `udp-natives-<host>` artifact). Falling back is not silent: the first open that has a watch tells an [EngineFellBack] that
 * names what to add; the opens after it do not tell it again.
 */
internal class NativeFirstDatagramEngine(
    private val native: QnetEngineLoad = QnetDatagramEngine.ofThisHost(),
    private val fallback: DatagramEngine = JdkDatagramEngine(),
) : DatagramEngine {
    /** Over the library of this host, with [factory] giving the native memory the engine's records and blocks live in. */
    constructor(factory: BufferFactory) : this(QnetDatagramEngine.ofThisHost(factory))

    private val told = AtomicBoolean(false)

    override val linksWaitBy: LinksWaitBy
        get() =
            when (native) {
                is QnetEngineLoad.Ready -> native.engine.linksWaitBy
                is QnetEngineLoad.Absent -> fallback.linksWaitBy
            }

    override fun networkChanged() =
        when (native) {
            is QnetEngineLoad.Ready -> native.engine.networkChanged()
            is QnetEngineLoad.Absent -> fallback.networkChanged()
        }

    override fun open(spec: LinkSpec): Opened =
        when (native) {
            is QnetEngineLoad.Ready -> native.engine.open(spec)
            is QnetEngineLoad.Absent -> {
                tellOnce(spec, native)
                fallback.open(spec)
            }
        }

    private fun tellOnce(
        spec: LinkSpec,
        absent: QnetEngineLoad.Absent,
    ) {
        if (spec.watch === Watch.Off || !told.compareAndSet(false, true)) return
        spec.watch.tell(
            DatagramLayer,
            Level.Warning,
        ) { EngineFellBack("qnet", "jdk", absent.why.message ?: absent.why.toString(), spec.at) }
    }
}
